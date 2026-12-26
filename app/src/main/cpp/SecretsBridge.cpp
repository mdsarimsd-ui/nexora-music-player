/**
 * SecretsBridge.cpp — Native secret vault for Nexora.
 *
 * Build-time secret injection writes `SecretsBridge_generated.h` (gitignored)
 * bound to the signing certificate's SHA-256 digest.
 *
 * Protection layers:
 *   - Secret encrypted at build time using a keystream derived from the
 *     signing certificate's SHA-256 fingerprint + salt, split into XOR fragments.
 *   - Raw secret never enters Java bytecode / DEX; signing runs in native C++.
 *   - Package allowlist (`com.nexora.app`, `com.lastwave.app`, and
 *     `com.tencent.qqmusic` for vivo) and signing certificate SHA-256 verification.
 *   - TracerPid anti-debugging enforced on non-debuggable builds.
 *   - Volatile stack scrubbing of secret buffers immediately after HMAC.
 */

#include "SecretsHelper.h"

#include <jni.h>
#include <cctype>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <chrono>
#include <iomanip>
#include <sstream>
#include <cstdio>
#include <cstdlib>

// Generated secrets (CI only). Public clones build without this file.
#if __has_include("SecretsBridge_generated.h")
#include "SecretsBridge_generated.h"
#else
constexpr char EXPECTED_CERT_PREFIX[] = "PLACEHOLDER_REPLACE_WITH_YOUR_CERT_SHA256";
static const uint8_t CLIENT_SECRET_SALT[16] = {0};
static constexpr size_t CLIENT_SECRET_TOTAL_LEN = 0;
static constexpr int CLIENT_SECRET_FRAGMENT_COUNT = 0;
struct Fragment { const uint8_t* data; uint8_t len; uint8_t mask; };
static const Fragment CLIENT_SECRET_FRAGMENTS[] = { {nullptr, 0, 0} };
#endif

namespace {

// Volatile sink to defeat dead code elimination / constant folding.
static volatile uint8_t g_sink = 0;

static bool isDebuggable(JNIEnv* env, jobject context) {
    jclass ctxCls = env->GetObjectClass(context);
    if (!ctxCls) return false;
    jmethodID getAppInfo = env->GetMethodID(ctxCls, "getApplicationInfo",
        "()Landroid/content/pm/ApplicationInfo;");
    if (!getAppInfo) return false;
    jobject appInfo = env->CallObjectMethod(context, getAppInfo);
    if (!appInfo || env->ExceptionCheck()) { env->ExceptionClear(); return false; }
    jclass appCls = env->GetObjectClass(appInfo);
    jfieldID flagsF = env->GetFieldID(appCls, "flags", "I");
    if (!flagsF) return false;
    const jint flags = env->GetIntField(appInfo, flagsF);
    constexpr jint kFlagDebuggable = 0x00000002;
    return (flags & kFlagDebuggable) != 0;
}

static bool isBeingDebugged() {
    FILE* fp = std::fopen("/proc/self/status", "r");
    if (!fp) return false;
    char line[128];
    int tracerPid = 0;
    while (std::fgets(line, sizeof(line), fp)) {
        if (std::strncmp(line, "TracerPid:", 10) == 0) {
            tracerPid = std::atoi(line + 10);
            break;
        }
    }
    std::fclose(fp);
    return tracerPid != 0;
}

/**
 * Verifies that the caller uses an official package name and is signed by the expected certificate.
 * Extracts the 32-byte SHA-256 certificate digest into outCertSha256.
 */
static bool verifyCallerSignature(JNIEnv* env, jobject context, uint8_t outCertSha256[32]) {
    if (!context) return false;

    jclass contextClass = env->GetObjectClass(context);
    if (!contextClass) return false;

    jmethodID getPackageName = env->GetMethodID(contextClass, "getPackageName", "()Ljava/lang/String;");
    if (!getPackageName) return false;
    auto packageName = static_cast<jstring>(env->CallObjectMethod(context, getPackageName));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
    if (!packageName) return false;

    // Package allowlist: standard Nexora client, legacy LastWave, and vivo Origin Island build.
    const char* pkgChars = env->GetStringUTFChars(packageName, nullptr);
    const bool pkgOk = lastwave::secrets::isAllowedCallerPackage(pkgChars);
    if (pkgChars) env->ReleaseStringUTFChars(packageName, pkgChars);
    if (!pkgOk) return false;

    const bool isPlaceholder = lastwave::secrets::isPlaceholderCertificate(EXPECTED_CERT_PREFIX);
    if (isPlaceholder) {
        // Fallback key for placeholder dev builds
        static const char devFallback[] = "LASTWAVE_DEV_FALLBACK_KEY";
        auto devHash = lastwave::secrets::crypto::sha256(
            reinterpret_cast<const uint8_t*>(devFallback), sizeof(devFallback) - 1);
        std::memcpy(outCertSha256, devHash.data(), 32);
        return true;
    }

    if (!isDebuggable(env, context) && isBeingDebugged()) {
        return false;
    }

    jmethodID getPackageManager = env->GetMethodID(contextClass, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    if (!getPackageManager) return false;
    jobject pm = env->CallObjectMethod(context, getPackageManager);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
    if (!pm) return false;

    jclass pmClass = env->GetObjectClass(pm);
    jmethodID getPackageInfo = env->GetMethodID(pmClass, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    if (!getPackageInfo) return false;

    jobjectArray signaturesArray = nullptr;

    // API 28+: query SigningInfo (0x08000000 = GET_SIGNING_CERTIFICATES).
    // On API 24-27 this flag succeeds without throwing and leaves signatures null,
    // so we always check signaturesArray and fall back to flag 64 (GET_SIGNATURES).
    jobject pkgInfo = env->CallObjectMethod(pm, getPackageInfo, packageName, static_cast<jint>(0x08000000));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        pkgInfo = nullptr;
    }
    if (pkgInfo) {
        jclass pkgInfoClass = env->GetObjectClass(pkgInfo);
        jfieldID signingInfoField = env->GetFieldID(pkgInfoClass, "signingInfo", "Landroid/content/pm/SigningInfo;");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            signingInfoField = nullptr;
        }
        if (signingInfoField) {
            jobject signingInfo = env->GetObjectField(pkgInfo, signingInfoField);
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (signingInfo) {
                jclass sigInfoClass = env->GetObjectClass(signingInfo);
                jmethodID getSigningCerts = env->GetMethodID(sigInfoClass, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    getSigningCerts = nullptr;
                }
                if (getSigningCerts) {
                    signaturesArray = static_cast<jobjectArray>(env->CallObjectMethod(signingInfo, getSigningCerts));
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        signaturesArray = nullptr;
                    }
                }
            }
        }
    }

    if (!signaturesArray || env->GetArrayLength(signaturesArray) == 0) {
        jobject legacyInfo = env->CallObjectMethod(pm, getPackageInfo, packageName, static_cast<jint>(64));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            legacyInfo = nullptr;
        }
        if (legacyInfo) {
            jclass legacyCls = env->GetObjectClass(legacyInfo);
            jfieldID sigField = env->GetFieldID(legacyCls, "signatures", "[Landroid/content/pm/Signature;");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                sigField = nullptr;
            }
            if (sigField) {
                signaturesArray = static_cast<jobjectArray>(env->GetObjectField(legacyInfo, sigField));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    signaturesArray = nullptr;
                }
            }
        }
    }
    if (!signaturesArray || env->GetArrayLength(signaturesArray) == 0) return false;

    jobject sig = env->GetObjectArrayElement(signaturesArray, 0);
    if (!sig) return false;

    jclass sigClass = env->GetObjectClass(sig);
    jmethodID toByteArray = env->GetMethodID(sigClass, "toByteArray", "()[B");
    if (!toByteArray) return false;
    auto certBytes = static_cast<jbyteArray>(env->CallObjectMethod(sig, toByteArray));
    if (!certBytes || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }

    const jsize certByteLen = env->GetArrayLength(certBytes);
    if (certByteLen <= 0) return false;
    auto* rawCert = env->GetByteArrayElements(certBytes, nullptr);
    if (!rawCert) return false;

    auto hash = lastwave::secrets::crypto::sha256(
        reinterpret_cast<const uint8_t*>(rawCert), static_cast<size_t>(certByteLen));
    env->ReleaseByteArrayElements(certBytes, rawCert, JNI_ABORT);

    char hexBuf[65] = {};
    for (size_t i = 0; i < 32; i++) {
        std::snprintf(hexBuf + i * 2, 3, "%02x", hash[i]);
    }

    const bool certMatches = lastwave::secrets::constantTimeCertHexEquals(hexBuf, EXPECTED_CERT_PREFIX);
    std::memset(hexBuf, 0, sizeof(hexBuf));
    if (!certMatches) return false;

    std::memcpy(outCertSha256, hash.data(), 32);
    return true;
}

static size_t reconstructClientSecret(
    const uint8_t certHash[32],
    uint8_t outSecret[128]
) {
    if (CLIENT_SECRET_FRAGMENT_COUNT <= 0 || CLIENT_SECRET_TOTAL_LEN == 0 || CLIENT_SECRET_TOTAL_LEN > 128) {
        return 0;
    }

    uint8_t ciphertext[128] = {0};
    size_t offset = 0;

    volatile int n = CLIENT_SECRET_FRAGMENT_COUNT ^ 0x5A;
    for (int i = 0; i < (n ^ 0x5A); i++) {
        const uint8_t len = CLIENT_SECRET_FRAGMENTS[i].len;
        const uint8_t mask = CLIENT_SECRET_FRAGMENTS[i].mask;
        g_sink = static_cast<uint8_t>(g_sink ^ static_cast<uint8_t>(len + mask + static_cast<uint8_t>(i * 31)));
        for (uint8_t j = 0; j < len; j++) {
            if (offset < sizeof(ciphertext)) {
                ciphertext[offset++] = static_cast<uint8_t>(
                    CLIENT_SECRET_FRAGMENTS[i].data[j] ^ mask ^ (g_sink & 0x00U));
            }
        }
    }

    uint8_t keystream[128] = {0};
    lastwave::secrets::deriveKeystream(
        certHash, 32, CLIENT_SECRET_SALT, 16, keystream, CLIENT_SECRET_TOTAL_LEN);

    for (size_t i = 0; i < CLIENT_SECRET_TOTAL_LEN; i++) {
        outSecret[i] = ciphertext[i] ^ keystream[i];
    }

    std::memset(ciphertext, 0, sizeof(ciphertext));
    std::memset(keystream, 0, sizeof(keystream));
    return CLIENT_SECRET_TOTAL_LEN;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_lastwave_app_data_lossless_NativeSecrets_nativeSignAddonRequest(
    JNIEnv* env,
    jclass,
    jobject context,
    jstring urlStr,
    jstring methodStr) {
    uint8_t certHash[32] = {0};
    if (!verifyCallerSignature(env, context, certHash)) {
        return env->NewStringUTF("");
    }

    if (!urlStr) return env->NewStringUTF("");
    const char* rawUrl = env->GetStringUTFChars(urlStr, nullptr);
    std::string url(rawUrl ? rawUrl : "");
    if (rawUrl) env->ReleaseStringUTFChars(urlStr, rawUrl);

    std::string path, token;
    if (!lastwave::secrets::parseAddonUrl(url, path, token)) {
        return env->NewStringUTF("");
    }

    std::string method = "GET";
    if (methodStr) {
        const char* rawMethod = env->GetStringUTFChars(methodStr, nullptr);
        if (rawMethod) {
            method = rawMethod;
            env->ReleaseStringUTFChars(methodStr, rawMethod);
        }
    }
    for (char& c : method) c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));

    const auto now = std::chrono::duration_cast<std::chrono::seconds>(
        std::chrono::system_clock::now().time_since_epoch()
    ).count();
    const std::string ts = std::to_string(now);

    uint8_t secretBuf[128] = {0};
    const size_t secretLen = reconstructClientSecret(certHash, secretBuf);
    std::memset(certHash, 0, sizeof(certHash));

    if (secretLen == 0) {
        return env->NewStringUTF("");
    }

    const std::string message = ts + "\n" + method + "\n" + path + "\n" + token;
    const auto signature = lastwave::secrets::crypto::hmacSha256(
        secretBuf, secretLen,
        reinterpret_cast<const uint8_t*>(message.data()), message.size()
    );

    // Volatile scrub secret buffer immediately after use
    volatile uint8_t* p = secretBuf;
    for (size_t i = 0; i < sizeof(secretBuf); i++) p[i] = 0;

    std::stringstream ss;
    for (uint8_t b : signature) {
        ss << std::hex << std::setw(2) << std::setfill('0') << static_cast<int>(b);
    }
    const std::string result = ts + "|" + ss.str();
    return env->NewStringUTF(result.c_str());
}
