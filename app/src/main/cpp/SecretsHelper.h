/*
 * Copyright (C) 2026 LastWave Authors (https://github.com/Clash-Projects/LastWave-Native)
 *
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * This file is part of Nexora.
 *
 * Nexora is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 *
 * Nexora is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Nexora. If not, see <https://www.gnu.org/licenses/>.
 */

#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace lastwave::secrets {

[[nodiscard]] inline bool isAllowedCallerPackage(const char* packageName) noexcept {
    if (packageName == nullptr) return false;
    return std::strcmp(packageName, "com.nexora.app") == 0 ||
        std::strcmp(packageName, "com.lastwave.app") == 0 ||
        std::strcmp(packageName, "com.tencent.qqmusic") == 0;
}

[[nodiscard]] inline bool isPlaceholderCertificate(const char* certPrefix) noexcept {
    if (certPrefix == nullptr) return false;
    return std::strncmp(certPrefix, "PLACEHOLDER", 11) == 0;
}

[[nodiscard]] inline char asciiLowerHex(char c) noexcept {
    return (c >= 'A' && c <= 'F') ? static_cast<char>(c + ('a' - 'A')) : c;
}

[[nodiscard]] inline bool constantTimeCertHexEquals(
    const char hexLower64[64],
    const char* expectedHex) noexcept {
    if (hexLower64 == nullptr || expectedHex == nullptr) return false;
    if (std::strlen(expectedHex) != 64U) return false;
    volatile int diff = 0;
    for (std::size_t i = 0; i < 64U; ++i) {
        const auto a = static_cast<unsigned char>(asciiLowerHex(hexLower64[i]));
        const auto b = static_cast<unsigned char>(asciiLowerHex(expectedHex[i]));
        diff |= static_cast<int>(a ^ b);
    }
    return diff == 0;
}

enum class CallerPolicyResult : std::uint8_t {
    kDeniedPackage = 0,
    kDeniedDebugger = 1,
    kDeniedCertificate = 2,
    kAllowedDevPlaceholder = 3,
    kAllowedReleaseCert = 4,
};

[[nodiscard]] inline CallerPolicyResult evaluateCallerPolicy(
    const char* packageName,
    const char* expectedCertPrefix,
    bool debuggableBuild,
    bool debuggerAttached,
    bool certSignatureMatched) noexcept {
    if (!isAllowedCallerPackage(packageName)) {
        return CallerPolicyResult::kDeniedPackage;
    }
    if (isPlaceholderCertificate(expectedCertPrefix)) {
        return CallerPolicyResult::kAllowedDevPlaceholder;
    }
    if (!debuggableBuild && debuggerAttached) {
        return CallerPolicyResult::kDeniedDebugger;
    }
    if (!certSignatureMatched) {
        return CallerPolicyResult::kDeniedCertificate;
    }
    return CallerPolicyResult::kAllowedReleaseCert;
}

[[nodiscard]] inline bool parseAddonUrl(
    const std::string& url,
    std::string& path,
    std::string& token) {
    const std::size_t scheme = url.find("://");
    const std::size_t pathStart = (scheme != std::string::npos)
        ? url.find('/', scheme + 3U)
        : url.find('/');
    if (pathStart == std::string::npos) {
        path = "/";
    } else {
        const std::size_t query = url.find_first_of("?#", pathStart);
        path = (query == std::string::npos)
            ? url.substr(pathStart)
            : url.substr(pathStart, query - pathStart);
    }
    const std::size_t aPos = path.find("/a/");
    if (aPos == std::string::npos) return false;
    const std::size_t tokStart = aPos + 3U;
    const std::size_t tokEnd = path.find('/', tokStart);
    token = (tokEnd == std::string::npos)
        ? path.substr(tokStart)
        : path.substr(tokStart, tokEnd - tokStart);
    return !token.empty();
}

namespace crypto {

[[nodiscard]] inline std::uint32_t ror(std::uint32_t x, std::uint32_t n) noexcept {
    return (x >> n) | (x << (32U - n));
}

inline void sha256ProcessBlock(std::uint32_t state[8], const std::uint8_t block[64]) noexcept {
    static constexpr std::array<std::uint32_t, 64> kRoundConstants = {
        0x428a2f98U, 0x71374491U, 0xb5c0fbcfU, 0xe9b5dba5U, 0x3956c25bU, 0x59f111f1U, 0x923f82a4U, 0xab1c5ed5U,
        0xd807aa98U, 0x12835b01U, 0x243185beU, 0x550c7dc3U, 0x72be5d74U, 0x80deb1feU, 0x9bdc06a7U, 0xc19bf174U,
        0xe49b69c1U, 0xefbe4786U, 0x0fc19dc6U, 0x240ca1ccU, 0x2de92c6fU, 0x4a7484aaU, 0x5cb0a9dcU, 0x76f988daU,
        0x983e5152U, 0xa831c66dU, 0xb00327c8U, 0xbf597fc7U, 0xc6e00bf3U, 0xd5a79147U, 0x06ca6351U, 0x14292967U,
        0x27b70a85U, 0x2e1b2138U, 0x4d2c6dfcU, 0x53380d13U, 0x650a7354U, 0x766a0abbU, 0x81c2c92eU, 0x92722c85U,
        0xa2bfe8a1U, 0xa81a664bU, 0xc24b8b70U, 0xc76c51a3U, 0xd192e819U, 0xd6990624U, 0xf40e3585U, 0x106aa070U,
        0x19a4c116U, 0x1e376c08U, 0x2748774cU, 0x34b0bcb5U, 0x391c0cb3U, 0x4ed8aa4aU, 0x5b9cca4fU, 0x682e6ff3U,
        0x748f82eeU, 0x78a5636fU, 0x84c87814U, 0x8cc70208U, 0x90befffaU, 0xa4506cebU, 0xbef9a3f7U, 0xc67178f2U,
    };

    std::uint32_t w[64]{};
    for (std::size_t i = 0; i < 16U; ++i) {
        w[i] = (static_cast<std::uint32_t>(block[i * 4U]) << 24U) |
               (static_cast<std::uint32_t>(block[i * 4U + 1U]) << 16U) |
               (static_cast<std::uint32_t>(block[i * 4U + 2U]) << 8U) |
               static_cast<std::uint32_t>(block[i * 4U + 3U]);
    }
    for (std::size_t i = 16U; i < 64U; ++i) {
        const std::uint32_t s0 = ror(w[i - 15U], 7U) ^ ror(w[i - 15U], 18U) ^ (w[i - 15U] >> 3U);
        const std::uint32_t s1 = ror(w[i - 2U], 17U) ^ ror(w[i - 2U], 19U) ^ (w[i - 2U] >> 10U);
        w[i] = w[i - 16U] + s0 + w[i - 7U] + s1;
    }

    std::uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    std::uint32_t e = state[4], f = state[5], g = state[6], h = state[7];

    for (std::size_t i = 0; i < 64U; ++i) {
        const std::uint32_t s1 = ror(e, 6U) ^ ror(e, 11U) ^ ror(e, 25U);
        const std::uint32_t ch = (e & f) ^ ((~e) & g);
        const std::uint32_t temp1 = h + s1 + ch + kRoundConstants[i] + w[i];
        const std::uint32_t s0 = ror(a, 2U) ^ ror(a, 13U) ^ ror(a, 22U);
        const std::uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        const std::uint32_t temp2 = s0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    state[4] += e; state[5] += f; state[6] += g; state[7] += h;
}

[[nodiscard]] inline std::vector<std::uint8_t> sha256(
    const std::uint8_t* data,
    std::size_t len) {
    std::uint32_t state[8] = {
        0x6a09e667U, 0xbb67ae85U, 0x3c6ef372U, 0xa54ff53aU,
        0x510e527fU, 0x9b05688cU, 0x1f83d9abU, 0x5be0cd19U,
    };
    const std::uint64_t totalBits = static_cast<std::uint64_t>(len) * 8ULL;
    const std::size_t fullBlocks = len / 64U;
    for (std::size_t i = 0; i < fullBlocks; ++i) {
        sha256ProcessBlock(state, data + i * 64U);
    }
    std::uint8_t tail[128]{};
    std::size_t rem = len % 64U;
    if (rem > 0U) {
        std::memcpy(tail, data + fullBlocks * 64U, rem);
    }
    tail[rem++] = 0x80U;
    const std::size_t padTo = (rem <= 56U) ? 56U : 120U;
    std::memset(tail + rem, 0, padTo - rem);
    for (int i = 7; i >= 0; --i) {
        tail[padTo + static_cast<std::size_t>(7 - i)] =
            static_cast<std::uint8_t>(totalBits >> (static_cast<unsigned>(i) * 8U));
    }
    for (std::size_t i = 0; i < (padTo + 8U) / 64U; ++i) {
        sha256ProcessBlock(state, tail + i * 64U);
    }
    std::vector<std::uint8_t> out(32);
    for (std::size_t i = 0; i < 8U; ++i) {
        out[i * 4U]      = static_cast<std::uint8_t>(state[i] >> 24U);
        out[i * 4U + 1U] = static_cast<std::uint8_t>(state[i] >> 16U);
        out[i * 4U + 2U] = static_cast<std::uint8_t>(state[i] >> 8U);
        out[i * 4U + 3U] = static_cast<std::uint8_t>(state[i]);
    }
    return out;
}

[[nodiscard]] inline std::vector<std::uint8_t> hmacSha256(
    const std::uint8_t* key,
    std::size_t keyLen,
    const std::uint8_t* msg,
    std::size_t msgLen) {
    std::uint8_t kBlock[64]{};
    if (keyLen > 64U) {
        const auto hashed = sha256(key, keyLen);
        std::memcpy(kBlock, hashed.data(), 32U);
    } else if (keyLen > 0U && key != nullptr) {
        std::memcpy(kBlock, key, keyLen);
    }
    std::vector<std::uint8_t> iBuf(64U + msgLen);
    std::uint8_t opad[64U + 32U]{};
    for (std::size_t i = 0; i < 64U; ++i) {
        iBuf[i] = static_cast<std::uint8_t>(kBlock[i] ^ 0x36U);
        opad[i] = static_cast<std::uint8_t>(kBlock[i] ^ 0x5cU);
    }
    if (msgLen > 0U && msg != nullptr) {
        std::memcpy(iBuf.data() + 64U, msg, msgLen);
    }
    const auto innerHash = sha256(iBuf.data(), iBuf.size());
    std::memcpy(opad + 64U, innerHash.data(), 32U);
    return sha256(opad, sizeof(opad));
}

}  // namespace crypto

inline void deriveKeystream(
    const std::uint8_t* keyBytes,
    std::size_t keyLen,
    const std::uint8_t* salt,
    std::size_t saltLen,
    std::uint8_t* out,
    std::size_t length) {
    std::size_t generated = 0;
    std::uint32_t counter = 0;
    while (generated < length) {
        std::vector<std::uint8_t> msg(saltLen + 4U);
        if (saltLen > 0U && salt != nullptr) {
            std::memcpy(msg.data(), salt, saltLen);
        }
        msg[saltLen]      = static_cast<std::uint8_t>((counter >> 24U) & 0xFFU);
        msg[saltLen + 1U] = static_cast<std::uint8_t>((counter >> 16U) & 0xFFU);
        msg[saltLen + 2U] = static_cast<std::uint8_t>((counter >> 8U) & 0xFFU);
        msg[saltLen + 3U] = static_cast<std::uint8_t>(counter & 0xFFU);
        const auto block = crypto::hmacSha256(keyBytes, keyLen, msg.data(), msg.size());
        const std::size_t toCopy = std::min(block.size(), length - generated);
        std::memcpy(out + generated, block.data(), toCopy);
        generated += toCopy;
        ++counter;
    }
}

}  // namespace lastwave::secrets
