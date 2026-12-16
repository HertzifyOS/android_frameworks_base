package android.security.trickystore;

import android.os.Build;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;
import android.util.Xml;

import com.android.internal.org.bouncycastle.asn1.*;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.security.*;
import java.security.cert.*;
import java.time.LocalDate;

/**
 * @hide
 */
public final class AttestationUtils {
    private static final String TAG = "AttestationUtils";

    private static byte[] sBootKey;
    private static byte[] sBootHash;
    private static volatile boolean sTeeBroken = false;
    private static volatile int sKeyMintAidlVersion = 0;
    private static volatile int sKeymasterHidlVersion = 0;

    private AttestationUtils() {}

    public static void setTeeBroken(boolean broken) {
        sTeeBroken = broken;
    }

    public static boolean isTeeBroken() {
        return sTeeBroken;
    }

    public static byte[] getBootKey() {
        if (sBootKey == null) {
            sBootKey = getBootKeyFromProp();
        }
        if (sBootKey == null && !sTeeBroken) {
            extractBootHashFromTee();
        }
        if (sBootKey == null) {
            sBootKey = generateRandomBytes(32);
        }
        return sBootKey;
    }

    public static byte[] getBootKeyFromProp() {
        String digest = SystemProperties.get("ro.boot.vbmeta.public_key_digest", null);
        if (digest == null || digest.length() != 64) {
            return null;
        }
        try {
            return hexStringToByteArray(digest);
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] getBootHash() {
        if (sBootHash == null) {
            sBootHash = getBootHashFromProp();
            if (sBootHash == null && !sTeeBroken) {
                sBootHash = extractBootHashFromTee();
            }
            if (sBootHash == null) {
                Log.w(TAG, "Failed to get boot hash from prop and TEE, using random bytes");
                sBootHash = generateRandomBytes(32);
            }
        }
        return sBootHash;
    }

    public static void initBootHash() {
        Log.i(TAG, "initBootHash: Starting boot hash initialization");
        byte[] hash = getBootHashFromProp();
        if (hash != null) {
            sBootHash = hash;
            Log.i(TAG, "initBootHash: Boot hash already set from prop: " + bytesToHex(hash));
            return;
        }
        Log.i(TAG, "initBootHash: No prop set, attempting TEE extraction");
        hash = extractBootHashFromTee();
        if (hash != null) {
            sBootHash = hash;
            Log.i(TAG, "initBootHash: TEE extraction successful, setting prop");
            setVbmetaDigestProp(bytesToHex(hash));
        } else {
            Log.e(TAG, "initBootHash: Failed to extract boot hash from TEE");
        }
    }

    private static void setVbmetaDigestProp(String digest) {
        try {
            SystemProperties.set("ro.boot.vbmeta.digest", digest);
            Log.i(TAG, "Set ro.boot.vbmeta.digest property to TEE boot hash");
        } catch (Exception e) {
            Log.e(TAG, "Failed to set vbmeta.digest property", e);
        }
    }

    private static byte[] extractBootHashFromTee() {
        try {
            String alias = "trickystore_attestation_key";
            
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(alias,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAttestationChallenge(new byte[32])
                    .build();
            kpg.initialize(spec);
            kpg.generateKeyPair();
            
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            java.security.cert.Certificate[] chain = ks.getCertificateChain(alias);
            
            if (chain == null || chain.length == 0) {
                Log.e(TAG, "No certificate chain from AndroidKeyStore");
                ks.deleteEntry(alias);
                return null;
            }
            
            X509Certificate leafCert = (X509Certificate) chain[0];
            byte[] extValue = leafCert.getExtensionValue("1.3.6.1.4.1.11129.2.1.17");
            
            ks.deleteEntry(alias);
            
            if (extValue == null) {
                Log.e(TAG, "No attestation extension in certificate");
                return null;
            }
            
            ASN1InputStream ais = new ASN1InputStream(extValue);
            ASN1OctetString octet = (ASN1OctetString) ais.readObject();
            ais.close();
            
            ASN1InputStream seqStream = new ASN1InputStream(octet.getOctets());
            ASN1Sequence keyDesc = (ASN1Sequence) seqStream.readObject();
            seqStream.close();
            
            ASN1Sequence teeEnforced = (ASN1Sequence) keyDesc.getObjectAt(7);
            
            for (int i = 0; i < teeEnforced.size(); i++) {
                ASN1TaggedObject tagged = (ASN1TaggedObject) teeEnforced.getObjectAt(i);
                if (tagged.getTagNo() == 704) {
                    ASN1Sequence rootOfTrust = (ASN1Sequence) tagged.getBaseObject();
                    if (rootOfTrust.size() >= 4) {
                        if (sBootKey == null) {
                            byte[] key = ((ASN1OctetString) rootOfTrust.getObjectAt(0)).getOctets();
                            if (isNonZero(key)) {
                                sBootKey = key;
                            }
                        }
                        ASN1OctetString bootHashOctet = (ASN1OctetString) rootOfTrust.getObjectAt(3);
                        byte[] hash = bootHashOctet.getOctets();
                        Log.i(TAG, "Extracted boot hash from TEE: " + bytesToHex(hash));
                        return hash;
                    }
                }
            }
            
            Log.e(TAG, "RootOfTrust not found in TEE enforced list");
            return null;
        } catch (Exception e) {
            Log.e(TAG, "Failed to extract boot hash from TEE", e);
            return null;
        }
    }

    private static boolean isNonZero(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        for (byte b : bytes) {
            if (b != 0) return true;
        }
        return false;
    }

    public static byte[] getBootHashFromProp() {
        String digest = SystemProperties.get("ro.boot.vbmeta.digest", null);
        if (digest == null || digest.isEmpty() || digest.length() != 64) {
            return null;
        }
        try {
            return hexStringToByteArray(digest);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse vbmeta.digest", e);
            return null;
        }
    }

    public static int getOsVersion() {
        switch (Build.VERSION.SDK_INT) {
            case Build.VERSION_CODES.Q: return 100000;
            case Build.VERSION_CODES.R: return 110000;
            case Build.VERSION_CODES.S: return 120000;
            case Build.VERSION_CODES.S_V2: return 120100;
            case Build.VERSION_CODES.TIRAMISU: return 130000;
            case Build.VERSION_CODES.UPSIDE_DOWN_CAKE: return 140000;
            case Build.VERSION_CODES.VANILLA_ICE_CREAM: return 150000;
            default: return Build.VERSION.SDK_INT >= 37 ? 170000 : 160000;
        }
    }

    public static int getAttestVersion() {
        final int aidlVersion = getKeyMintAidlVersion();
        if (aidlVersion > 0) {
            // KeyMint AIDL backend: cap at 300 since v400+ needs a build-matching moduleHash.
            return Math.max(100, Math.min(aidlVersion * 100, 300));
        }

        // Legacy Keymaster HIDL backend (no KeyMint AIDL HAL): report pre-KeyMint
        // attestation version based on detected HIDL version.
        final int hidlKm = getKeymasterHidlVersion();
        if (hidlKm >= 40) return 4;
        if (hidlKm >= 30) return 3;
        return 4;
    }

    public static int getKeymasterVersion() {
        final int attestVersion = getAttestVersion();
        if (attestVersion < 100) {
            final int hidlKm = getKeymasterHidlVersion();
            if (hidlKm > 0) {
                return hidlKm;
            }
            return 41;
        }
        return attestVersion;
    }

    private static int getKeyMintAidlVersion() {
        int cached = sKeyMintAidlVersion;
        if (cached != 0) return cached;

        synchronized (AttestationUtils.class) {
            cached = sKeyMintAidlVersion;
            if (cached != 0) return cached;

            int detected = detectKeyMintAidlFromVintf();
            if (detected <= 0) {
                detected = detectKeyMintAidlFromService();
            }
            sKeyMintAidlVersion = detected > 0 ? detected : -1;
            return sKeyMintAidlVersion;
        }
    }

    private static int detectKeyMintAidlFromVintf() {
        int best = findHalVersionInVintf("android.hardware.security.keymint.IKeyMintDevice/",
                new String[]{"4", "3", "2", "1"}, new int[]{4, 3, 2, 1});
        if (best > 0) return best;

        return scanManifestForHal("android.hardware.security.keymint.IKeyMintDevice", "aidl",
                new String[]{"4", "3", "2", "1"}, new int[]{4, 3, 2, 1});
    }

    private static int detectKeyMintAidlFromService() {
        try {
            String[] services = ServiceManager.listServices();
            if (services == null) return -1;
            for (String name : services) {
                if (name != null && name.startsWith("android.hardware.security.keymint.IKeyMintDevice/")) {
                    return 3;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static int getKeymasterHidlVersion() {
        int cached = sKeymasterHidlVersion;
        if (cached != 0) return cached;

        synchronized (AttestationUtils.class) {
            cached = sKeymasterHidlVersion;
            if (cached != 0) return cached;

            int detected = findHalVersionInVintf("android.hardware.keymaster@",
                    new String[]{"4.1", "4.0", "3.0"}, new int[]{41, 40, 30});
            if (detected <= 0) {
                detected = scanManifestForHal("android.hardware.keymaster", "hidl",
                        new String[]{"4.1", "4.0", "3.0"}, new int[]{41, 40, 30});
            }
            sKeymasterHidlVersion = detected > 0 ? detected : -1;
            return sKeymasterHidlVersion;
        }
    }

    private static int findHalVersionInVintf(String prefix, String[] verPrefixes, int[] verCodes) {
        try {
            Class<?> vintfClass = Class.forName("android.os.VintfObject");
            Method method = vintfClass.getMethod("getHalNamesAndVersions");
            String[] entries = (String[]) method.invoke(null);
            if (entries == null) return -1;

            int best = -1;
            for (String entry : entries) {
                if (entry == null || !entry.startsWith(prefix)) continue;
                String rest = entry.substring(prefix.length());
                for (int i = 0; i < verPrefixes.length; i++) {
                    if (rest.startsWith(verPrefixes[i])) {
                        best = Math.max(best, verCodes[i]);
                    }
                }
            }
            return best;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int scanManifestForHal(String targetName, String expectedFormat,
            String[] verTokens, int[] verCodes) {
        final String[] dirs = {
                "/vendor/etc/vintf", "/odm/etc/vintf",
                "/system/etc/vintf", "/system_ext/etc/vintf"
        };
        int best = -1;
        for (String dir : dirs) {
            best = Math.max(best, parseManifestFile(new File(dir, "manifest.xml"),
                    targetName, expectedFormat, verTokens, verCodes));
            File[] fragments = new File(dir, "manifest").listFiles();
            if (fragments == null) continue;
            for (File fragment : fragments) {
                if (fragment.isFile() && fragment.getName().endsWith(".xml")) {
                    best = Math.max(best, parseManifestFile(fragment,
                            targetName, expectedFormat, verTokens, verCodes));
                }
            }
        }
        return best;
    }

    private static int parseManifestFile(File file, String targetName, String expectedFormat,
            String[] verTokens, int[] verCodes) {
        if (!file.isFile()) return -1;
        int best = -1;
        try (FileInputStream stream = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(stream, "UTF-8");

            boolean inTargetHal = false;
            String halName = null;
            int localVer = -1;

            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT;
                    event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("hal".equals(tag)) {
                        String format = parser.getAttributeValue(null, "format");
                        inTargetHal = (format == null && "hidl".equals(expectedFormat))
                                || expectedFormat.equals(format);
                        halName = null;
                        localVer = -1;
                    } else if (inTargetHal && "name".equals(tag)) {
                        String text = parser.nextText().trim();
                        if (halName == null) {
                            halName = text;
                        }
                    } else if (inTargetHal && ("version".equals(tag) || "fqname".equals(tag))) {
                        String val = parser.nextText().trim();
                        for (int i = 0; i < verTokens.length; i++) {
                            if (val.contains(verTokens[i])) {
                                localVer = Math.max(localVer, verCodes[i]);
                            }
                        }
                    }
                } else if (event == XmlPullParser.END_TAG && "hal".equals(parser.getName())) {
                    if (inTargetHal && targetName.equals(halName) && localVer > 0) {
                        best = Math.max(best, localVer);
                    }
                    inTargetHal = false;
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    public static int getPatchLevel(boolean isLong) {
        TrickyStoreService.CustomPatchLevel customLevel = 
            TrickyStoreService.getInstance().getCustomPatchLevel();
        if (customLevel != null && customLevel.system != null) {
            Integer parsed = parsePatchLevel(customLevel.system, isLong);
            if (parsed != null) return parsed;
        }
        return convertPatchLevel(Build.VERSION.SECURITY_PATCH, isLong);
    }

    public static int getVendorPatchLevel(boolean isLong) {
        TrickyStoreService.CustomPatchLevel customLevel = 
            TrickyStoreService.getInstance().getCustomPatchLevel();
        if (customLevel != null && customLevel.vendor != null) {
            Integer parsed = parsePatchLevel(customLevel.vendor, isLong);
            if (parsed != null) return parsed;
        }
        return convertPatchLevel(Build.VERSION.SECURITY_PATCH, isLong);
    }

    public static int getBootPatchLevel(boolean isLong) {
        TrickyStoreService.CustomPatchLevel customLevel = 
            TrickyStoreService.getInstance().getCustomPatchLevel();
        if (customLevel != null && customLevel.boot != null) {
            Integer parsed = parsePatchLevel(customLevel.boot, isLong);
            if (parsed != null) return parsed;
        }
        return convertPatchLevel(Build.VERSION.SECURITY_PATCH, isLong);
    }

    private static Integer parsePatchLevel(String value, boolean isLong) {
        if (value == null || value.equalsIgnoreCase("no") || value.equalsIgnoreCase("prop")) {
            return null;
        }
        LocalDate now = LocalDate.now();
        value = value.toUpperCase()
                .replace("YYYY", String.format("%04d", now.getYear()))
                .replace("MM", String.format("%02d", now.getMonthValue()))
                .replace("DD", String.format("%02d", now.getDayOfMonth()));

        String normalized = value.replace("-", "");
        try {
            if (normalized.length() == 8) {
                int year = Integer.parseInt(normalized.substring(0, 4));
                int month = Integer.parseInt(normalized.substring(4, 6));
                int day = Integer.parseInt(normalized.substring(6, 8));
                return isLong ? year * 10000 + month * 100 + day : year * 100 + month;
            } else if (normalized.length() == 6) {
                int year = Integer.parseInt(normalized.substring(0, 4));
                int month = Integer.parseInt(normalized.substring(4, 6));
                return isLong ? year * 10000 + month * 100 : year * 100 + month;
            }
        } catch (NumberFormatException e) {
            Log.e(TAG, "Failed to parse patch level: " + value, e);
        }
        return null;
    }

    public static int convertPatchLevel(String patchString, boolean isLong) {
        try {
            String[] parts = patchString.split("-");
            if (isLong && parts.length >= 3) {
                return Integer.parseInt(parts[0]) * 10000 + 
                       Integer.parseInt(parts[1]) * 100 + 
                       Integer.parseInt(parts[2]);
            } else if (parts.length >= 2) {
                return Integer.parseInt(parts[0]) * 100 + Integer.parseInt(parts[1]);
            }
        } catch (Exception e) {
            Log.e(TAG, "Invalid patch level format: " + patchString, e);
        }
        return 202404;
    }

    public static byte[] computeModuleHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(new byte[0]);
        } catch (Exception e) {
            Log.e(TAG, "Failed to compute module hash", e);
            return new byte[32];
        }
    }

    private static byte[] generateRandomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static byte[] hexStringToByteArray(String hex) {
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
