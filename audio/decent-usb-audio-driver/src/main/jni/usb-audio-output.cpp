/**
 * @file usb-audio-output.cpp
 * @brief Direct USB audio output via Linux usbdevfs isochronous transfers.
 *
 * Pipeline: pre-allocated ring buffer of USB_AUDIO_NUM_URBS (= 80) URBs.
 * No malloc/free during streaming — completely avoids ARM MTE pointer tag
 * issues on Samsung devices.
 *
 * ISO URBs with ISO_ASAP complete in FIFO order, so we use a simple ring
 * with submit/reap indices. No need to identify which URB was reaped.
 */

#include "usb-audio-output.h"

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <new>
#include <unistd.h>
#include <time.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <linux/usb/ch9.h>

#ifndef USBDEVFS_URB_ISO_ASAP
#define USBDEVFS_URB_ISO_ASAP 0x02
#endif

#define TAG "UsbAudioOutput"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ── Float → PCM conversion ──────────────────────────────────────────

static inline float clampf(float v) {
    if (!std::isfinite(v)) return 0.0f;
    return v > 1.0f ? 1.0f : (v < -1.0f ? -1.0f : v);
}

static inline uint32_t nextXorShift32(uint32_t &state) {
    uint32_t x = state == 0U ? 0x6D2B79F5U : state;
    x ^= x << 13U;
    x ^= x >> 17U;
    x ^= x << 5U;
    state = x;
    return x;
}

static inline double tpdfDitherLsb(uint32_t &state) {
    constexpr double kInv24 = 1.0 / 16777216.0;
    const double u1 = static_cast<double>(nextXorShift32(state) >> 8U) * kInv24 - 0.5;
    const double u2 = static_cast<double>(nextXorShift32(state) >> 8U) * kInv24 - 0.5;
    return u1 + u2;
}

static bool ensureBufferCapacity(uint8_t *&buf, int32_t &capacity, int32_t neededBytes) {
    if (neededBytes <= 0) return false;
    if (buf != nullptr && capacity >= neededBytes) return true;
    auto *resized = static_cast<uint8_t *>(realloc(buf, static_cast<size_t>(neededBytes)));
    if (!resized) {
        LOGE("ensureBufferCapacity: OOM allocating %d bytes", neededBytes);
        return false;
    }
    buf = resized;
    capacity = neededBytes;
    return true;
}

// Bit-perfect float→int conversion matching FFmpeg's libswresample normalization.
// FFmpeg normalizes: int / 2^N (e.g., int16 / 32768.0).
// Reconversion: float × 2^N gives exact round-trip for 16-bit and 24-bit because:
//   - 2^N is exactly representable in float32 (power of 2)
//   - float32 has 24-bit mantissa, covering int16 (16-bit) and int24 (24-bit) exactly
// Clamp after scaling to handle the asymmetry: -1.0 × 32768 = -32768 (valid min),
// but +1.0 × 32768 = 32768 (exceeds max 32767, needs clamping).

static void convertFloatToInt16(const float *src, uint8_t *dst, int n, uint32_t &ditherState) {
    auto *out = reinterpret_cast<int16_t *>(dst);
    for (int i = 0; i < n; i++) {
        double s = static_cast<double>(clampf(src[i])) * 32768.0 + tpdfDitherLsb(ditherState);
        long long v = std::llround(s);
        if (v > 32767LL) v = 32767LL;
        if (v < -32768LL) v = -32768LL;
        out[i] = static_cast<int16_t>(v);
    }
}
static void convertFloatToInt24(const float *src, uint8_t *dst, int n, uint32_t &ditherState) {
    for (int i = 0; i < n; i++) {
        double s = static_cast<double>(clampf(src[i])) * 8388608.0 + tpdfDitherLsb(ditherState);
        long long v = std::llround(s);
        if (v > 8388607LL) v = 8388607LL;
        if (v < -8388608LL) v = -8388608LL;
        dst[i*3] = static_cast<uint8_t>(v & 0xFF);
        dst[i*3+1] = static_cast<uint8_t>((v >> 8) & 0xFF);
        dst[i*3+2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    }
}
static void convertFloatToInt32(const float *src, uint8_t *dst, int n) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    for (int i = 0; i < n; i++) {
        // Use double: float32 can't represent 2147483648.0 exactly (needs 31 bits,
        // float32 has 24-bit mantissa). Double has 53-bit mantissa — sufficient.
        double s = static_cast<double>(clampf(src[i])) * 2147483648.0;
        long long v = std::llround(s);
        if (v > 2147483647LL) v = 2147483647LL;
        if (v < -2147483648LL) v = -2147483648LL;
        out[i] = static_cast<int32_t>(v);
    }
}

// ── Ring buffer management ──────────────────────────────────────────

/**
 * Allocate all URB slots in the ring buffer.
 * Called once at stream creation. All memory stays alive until destroy.
 */
static bool allocRing(UsbAudioContext *ctx) {
    size_t urbStructSize = sizeof(struct usbdevfs_urb) +
                           USB_AUDIO_PACKETS_PER_URB * sizeof(struct usbdevfs_iso_packet_desc);
    for (int i = 0; i < USB_AUDIO_NUM_URBS; i++) {
        ctx->ring[i].urb = (struct usbdevfs_urb *)calloc(1, urbStructSize);
        ctx->ring[i].buffer = (uint8_t *)malloc(USB_AUDIO_URB_BUFFER_SIZE);
        ctx->ring[i].dataLength = 0;
        if (!ctx->ring[i].urb || !ctx->ring[i].buffer) {
            LOGE("allocRing: OOM at slot %d", i);
            // Free what we allocated
            for (int j = 0; j <= i; j++) {
                free(ctx->ring[j].urb);
                free(ctx->ring[j].buffer);
            }
            return false;
        }
    }
    ctx->ringAllocated = true;
    return true;
}

/**
 * Free all URB slots. Called once at stream destruction.
 */
static void freeRing(UsbAudioContext *ctx) {
    if (!ctx->ringAllocated) return;
    for (int i = 0; i < USB_AUDIO_NUM_URBS; i++) {
        free(ctx->ring[i].urb);
        free(ctx->ring[i].buffer);
        ctx->ring[i].urb = nullptr;
        ctx->ring[i].buffer = nullptr;
    }
    ctx->ringAllocated = false;
}

// ── USB helpers ─────────────────────────────────────────────────────

static double packetPeriodMicroframes(const UsbAudioContext *ctx) {
    const int interval = ctx->dataInterval > 0 ? ctx->dataInterval : 1;
    if (ctx->usbSpeed == USB_SPEED_FULL) {
        // Full-speed bInterval counts 1 ms frames, not an exponent.
        return 8.0 * interval;
    }
    const int exponent = std::min(interval - 1, 15);
    return static_cast<double>(1u << exponent);
}

// ── Continuous feedback ─────────────────────────────────────────────

/**
 * Allocate and initialize the feedback URB (called once at creation).
 */
static bool allocFeedbackUrb(UsbAudioContext *ctx) {
    size_t sz = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    ctx->feedbackUrb = (struct usbdevfs_urb *)calloc(1, sz);
    if (!ctx->feedbackUrb) return false;
    ctx->feedbackInFlight = false;
    memset(ctx->feedbackBuffer, 0, sizeof(ctx->feedbackBuffer));
    return true;
}

/**
 * Submit the feedback URB to read the DAC's async feedback endpoint.
 * The endpoint returns 4 bytes (Q16.16 format) reporting the DAC's
 * actual frames-per-microframe.
 */
static bool submitFeedbackUrb(UsbAudioContext *ctx) {
    if (!ctx->continuousFeedback || ctx->endpointFeedback <= 0 || !ctx->feedbackUrb ||
        ctx->feedbackInFlight)
        return false;

    struct usbdevfs_urb *u = ctx->feedbackUrb;
    size_t sz = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    memset(u, 0, sz);
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->endpoint = (unsigned char)ctx->endpointFeedback;
    u->buffer = ctx->feedbackBuffer;
    u->buffer_length = ctx->feedbackPacketSize;
    u->number_of_packets = 1;
    u->iso_frame_desc[0].length = ctx->feedbackPacketSize;

    if (ioctl(ctx->fd, USBDEVFS_SUBMITURB, u) < 0) {
        LOGW("submitFeedbackUrb: failed errno=%d (%s)", errno, strerror(errno));
        return false;
    }
    ctx->feedbackInFlight = true;
    return true;
}

/**
 * Process a completed feedback URB: parse the DAC's clock rate and
 * update calibratedFpmf for real-time clock tracking.
 */
static std::atomic<int64_t> g_feedbackCount{0};

static void handleFeedbackCompletion(UsbAudioContext *ctx) {
    ctx->feedbackInFlight = false;
    const int64_t fbCount = g_feedbackCount.fetch_add(1, std::memory_order_relaxed) + 1;

    if (ctx->sampleRate > 0 && ctx->feedbackUrb->iso_frame_desc[0].actual_length >=
            static_cast<unsigned>(ctx->feedbackPacketSize)) {
        uint8_t *fb = ctx->feedbackBuffer;
        uint32_t raw = fb[0] | (fb[1] << 8) | (fb[2] << 16);
        if (ctx->feedbackPacketSize == 4) raw |= static_cast<uint32_t>(fb[3]) << 24;
        double newFpmf = raw / (ctx->feedbackPacketSize == 3 ? 16384.0 : 65536.0);

        // Feedback describes its service interval; scale to the data
        // endpoint's interval before sizing packets.
        const double period = ctx->usbSpeed == USB_SPEED_FULL
                ? static_cast<double>(ctx->dataInterval)
                : packetPeriodMicroframes(ctx);
        const double nominal = ctx->sampleRate * period / 8000.0;
        newFpmf *= period;
        if (newFpmf > nominal * 0.99 && newFpmf < nominal * 1.01) {
            ctx->calibratedFpmf = newFpmf;
            // Log only every 10000th feedback — logging in the audio path is expensive
            if (fbCount % 10000 == 0) {
                LOGI("Feedback #%lld: fpmf=%.4f (%.1f Hz)",
                     (long long)fbCount, newFpmf, newFpmf * 8000.0);
            }
        }
    }

    // Resubmit for continuous tracking, but never while tearing the stream down.
    if (ctx->running.load()) submitFeedbackUrb(ctx);
}

// ── ISO URB submission / reap ───────────────────────────────────────

/**
 * Submit the URB at ring[submitIdx] with the given packet layout.
 * @param numPackets  Actual number of packets (no zero-length padding)
 * Returns 0 on success, -1 on error.
 */
static int submitRingUrb(UsbAudioContext *ctx, const int *pktSizes, int numPackets, int totalBytes) {
    UrbSlot *slot = &ctx->ring[ctx->submitIdx];
    struct usbdevfs_urb *u = slot->urb;

    // Clear the full URB struct including iso_frame_desc (stale actual_length/status)
    size_t clearSize = sizeof(struct usbdevfs_urb) +
                       numPackets * sizeof(struct usbdevfs_iso_packet_desc);
    memset(u, 0, clearSize);

    u->type = USBDEVFS_URB_TYPE_ISO;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->endpoint = (unsigned char)ctx->endpointOut;
    u->buffer = slot->buffer;
    u->buffer_length = totalBytes;
    u->number_of_packets = numPackets;
    for (int i = 0; i < numPackets; i++)
        u->iso_frame_desc[i].length = (unsigned)pktSizes[i];

    slot->dataLength = totalBytes;

    int ret = ioctl(ctx->fd, USBDEVFS_SUBMITURB, u);
    if (ret < 0) {
        LOGE("SUBMITURB FAILED slot=%d ep=0x%02x bytes=%d pkts=%d errno=%d (%s)",
             ctx->submitIdx, ctx->endpointOut, totalBytes, numPackets, errno, strerror(errno));
        return -1;
    }

    ctx->submitIdx = (ctx->submitIdx + 1) % USB_AUDIO_NUM_URBS;
    ctx->urbsInFlight++;
    return 0;
}

/**
 * Reap the oldest submitted URB (at ring[reapIdx]).
 * ISO URBs with ISO_ASAP complete in FIFO order, so we always reap
 * the oldest one.
 *
 * IMPORTANT: REAPURBNDELAY returns ANY completed URB — audio or feedback.
 * If we get a feedback URB, we process it (update fpmf, resubmit) and
 * retry. This implements continuous real-time clock calibration on the
 * same thread as audio URB recycling — no second thread, no extra
 * synchronization.
 *
 * @param timeoutMs  Maximum wait in milliseconds
 * @return 0 = success (audio URB reaped), -1 = error, -2 = timeout
 */
static int reapOldestUrb(UsbAudioContext *ctx, int timeoutMs) {
    struct usbdevfs_urb *c = nullptr;

    // Poll with 125µs interval matching USB high-speed microframe timing.
    int iterations = timeoutMs * 8;  // 8 iterations per ms (125µs each)
    for (int i = 0; i < iterations; i++) {
        int ret = ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c);
        if (ret == 0 && c != nullptr) {
            // Check if this is a feedback URB (not an audio URB)
            if (c == ctx->feedbackUrb) {
                handleFeedbackCompletion(ctx);
                c = nullptr;  // retry — we need an audio URB
                continue;
            }
            // Audio URB reaped successfully
            ctx->reapIdx = (ctx->reapIdx + 1) % USB_AUDIO_NUM_URBS;
            ctx->urbsInFlight--;
            return 0;
        }
        if (ret < 0 && errno != EAGAIN) {
            LOGE("reapOldestUrb: error errno=%d (%s)", errno, strerror(errno));
            return -1;
        }
        usleep(125);  // 125µs = 1 USB microframe
    }
    return -2;  // timeout
}

/**
 * Drain ALL in-flight URBs. Blocks until every URB is reaped or timeout.
 * @return Number of URBs successfully drained
 */
static int drainAllUrbs(UsbAudioContext *ctx) {
    int drained = 0;
    int initialCount = ctx->urbsInFlight;
    LOGI("drainAllUrbs: draining %d URBs (feedback=%s)...",
         initialCount, ctx->feedbackInFlight ? "in-flight" : "idle");

    // Discard the feedback URB first so it doesn't interfere with draining
    if (ctx->feedbackInFlight && ctx->feedbackUrb) {
        ioctl(ctx->fd, USBDEVFS_DISCARDURB, ctx->feedbackUrb);
        // Reap returns completions from any endpoint. Audio URBs seen here must
        // still be counted, or the ring accounting below waits on URBs already gone.
        for (int i = 0; i < 500 && ctx->feedbackInFlight; i++) {
            struct usbdevfs_urb *c = nullptr;
            if (ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c) == 0 && c != nullptr) {
                if (c == ctx->feedbackUrb) {
                    ctx->feedbackInFlight = false;
                } else if (ctx->urbsInFlight > 0) {
                    ctx->reapIdx = (ctx->reapIdx + 1) % USB_AUDIO_NUM_URBS;
                    ctx->urbsInFlight--;
                    drained++;
                }
                continue;
            }
            if (errno != EAGAIN) break;
            usleep(100);
        }
    }

    // Phase 1: try to reap naturally (URBs that completed normally)
    while (ctx->urbsInFlight > 0) {
        int result = reapOldestUrb(ctx, 500);
        if (result == 0) {
            drained++;
        } else {
            break;
        }
    }

    if (ctx->urbsInFlight > 0) {
        LOGW("drainAllUrbs: %d/%d reaped naturally, discarding remaining %d",
             drained, initialCount, ctx->urbsInFlight);

        // Phase 2: DISCARD all remaining URBs first
        int toDiscard = ctx->urbsInFlight;
        for (int i = 0; i < toDiscard; i++) {
            int slotIdx = (ctx->reapIdx + i) % USB_AUDIO_NUM_URBS;
            ioctl(ctx->fd, USBDEVFS_DISCARDURB, ctx->ring[slotIdx].urb);
        }

        // Phase 3: Reap ALL pending completions from the event ring.
        // CRITICAL: Don't match 1:1 with discards — REAPURBNDELAY returns
        // completions from ANY endpoint in ANY order. We must drain the
        // entire completion queue to prevent event ring accumulation that
        // would corrupt future streams.
        int reaped = 0;
        for (int attempt = 0; attempt < 500 && reaped < toDiscard; attempt++) {
            struct usbdevfs_urb *c = nullptr;
            int ret = ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c);
            if (ret == 0 && c == ctx->feedbackUrb) {
                ctx->feedbackInFlight = false;
            } else if (ret == 0 && c != nullptr) {
                reaped++;
            } else if (ret < 0 && errno != EAGAIN) {
                LOGE("drainAllUrbs: reap error errno=%d", errno);
                break;
            } else {
                usleep(1000);  // 1ms
            }
        }
        LOGI("drainAllUrbs: discarded %d, reaped %d completions", toDiscard, reaped);
        drained += reaped;

        // Phase 4: Flush any remaining stale completions (from previous
        // sessions' leaked feedback URBs, etc.)
        for (int i = 0; i < 10; i++) {
            struct usbdevfs_urb *c = nullptr;
            if (ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c) == 0 && c != nullptr) {
                LOGW("drainAllUrbs: flushed stale completion %p", c);
                drained++;
            } else {
                break;
            }
        }
    }

    // Reset ring to clean state
    ctx->urbsInFlight = 0;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;
    ctx->frameAccumulator = 0.0;
    ctx->residualBytes = 0;
    memset(ctx->residualBuffer, 0, sizeof(ctx->residualBuffer));
    if (ctx->running.load() && ctx->endpointFeedback > 0 && !ctx->feedbackInFlight) {
        submitFeedbackUrb(ctx);
    }

    LOGI("drainAllUrbs: drained %d/%d, ring reset", drained, initialCount);
    return drained;
}

// ── JNI entry points ────────────────────────────────────────────────

// Forward declaration (defined after integer padding functions, non-static for native-audio-engine)
void submitPcmToUrbs(UsbAudioContext *ctx, const uint8_t *pcmData, int totalBytes);

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioCreate(
        JNIEnv *, jobject, jint fd, jint ifId, jint epOut, jint epFb,
        jint rate, jint ch, jint bits, jint maxPkt, jint dataInterval,
        jint feedbackPacketSize, jint feedbackInterval, jboolean continuousFeedback) {
    if (rate <= 0 || ch <= 0 || ch > 8 || (bits != 16 && bits != 24 && bits != 32)) {
        LOGE("Create: invalid audio format rate=%d ch=%d bits=%d", rate, ch, bits);
        return 0;
    }
    const int usbSpeed = ioctl(fd, USBDEVFS_GET_SPEED, 0);
    if (usbSpeed != USB_SPEED_FULL && usbSpeed != USB_SPEED_HIGH &&
        usbSpeed != USB_SPEED_SUPER && usbSpeed != USB_SPEED_SUPER_PLUS) {
        LOGE("Create: unsupported or unknown USB bus speed=%d; using Android audio output",
             usbSpeed);
        return 0;
    }
    LOGI("Create: fd=%d ep=0x%02x rate=%d ch=%d bits=%d maxPkt=%d",
         fd, epOut, rate, ch, bits, maxPkt);
    auto *ctx = new(std::nothrow) UsbAudioContext();
    if (!ctx) return 0;
    ctx->fd = fd;
    ctx->interfaceId = ifId;
    ctx->endpointOut = epOut;
    ctx->endpointFeedback = epFb;
    ctx->sampleRate = rate;
    ctx->channelCount = ch;
    ctx->bitDepth = bits;
    ctx->bytesPerSample = bits / 8;
    ctx->bytesPerFrame = (bits / 8) * ch;
    ctx->maxPacketSize = maxPkt;
    ctx->dataInterval = dataInterval > 0 ? dataInterval : 1;
    ctx->feedbackPacketSize = feedbackPacketSize == 3 || feedbackPacketSize == 4
            ? feedbackPacketSize : 4;
    ctx->feedbackInterval = feedbackInterval > 0 ? feedbackInterval : ctx->dataInterval;
    ctx->usbSpeed = usbSpeed;
    LOGI("Create descriptors: speed=%d dataInterval=%d feedbackPacket=%d "
         "feedbackInterval=%d maxPacket=%d", ctx->usbSpeed, ctx->dataInterval,
         ctx->feedbackPacketSize, ctx->feedbackInterval, ctx->maxPacketSize);
    ctx->running.store(false);
    ctx->transferBuffer = nullptr;
    ctx->transferBufferCapacity = 0;
    ctx->mergeBuffer = nullptr;
    ctx->mergeBufferCapacity = 0;
    ctx->ditherState = 0x6D2B79F5U;
    ctx->framesWritten = 0;
    ctx->interfaceClaimed = true;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;
    ctx->urbsInFlight = 0;
    ctx->ringAllocated = false;
    ctx->frameAccumulator = 0.0;
    ctx->calibratedFpmf = rate * packetPeriodMicroframes(ctx) / 8000.0;
    ctx->residualBytes = 0;
    memset(ctx->residualBuffer, 0, sizeof(ctx->residualBuffer));
    memset(ctx->ring, 0, sizeof(ctx->ring));
    ctx->feedbackUrb = nullptr;
    ctx->feedbackInFlight = false;
    ctx->continuousFeedback = continuousFeedback == JNI_TRUE && epFb > 0;
    memset(ctx->feedbackBuffer, 0, sizeof(ctx->feedbackBuffer));

    constexpr int32_t kInitialIoBufferBytes = 65536;
    if (!allocRing(ctx) ||
        !allocFeedbackUrb(ctx) ||
        !ensureBufferCapacity(ctx->transferBuffer, ctx->transferBufferCapacity, kInitialIoBufferBytes) ||
        !ensureBufferCapacity(ctx->mergeBuffer, ctx->mergeBufferCapacity, kInitialIoBufferBytes)) {
        free(ctx->mergeBuffer);
        free(ctx->transferBuffer);
        free(ctx->feedbackUrb);
        freeRing(ctx);
        delete ctx;
        return 0;
    }

    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioSetAltSetting(
        JNIEnv *, jobject, jlong h, jint alt) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    struct usbdevfs_setinterface si = {};
    si.interface = (unsigned)ctx->interfaceId;
    si.altsetting = (unsigned)alt;
    int r = ioctl(ctx->fd, USBDEVFS_SETINTERFACE, &si);
    LOGI("setAlt(%d,%d): ret=%d errno=%d", ctx->interfaceId, alt, r, errno);
    return r >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioSetSampleRate(
        JNIEnv *, jobject, jlong h, jint rate, jint csId) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || rate <= 0) return JNI_FALSE;
    ctx->sampleRate = rate;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioStart(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || ctx->sampleRate <= 0 || ctx->channelCount <= 0 || ctx->bytesPerFrame <= 0) {
        return JNI_FALSE;
    }
    ctx->running.store(true);
    ctx->framesWritten = 0;
    ctx->submitIdx = 0;
    ctx->reapIdx = 0;
    ctx->urbsInFlight = 0;
    ctx->frameAccumulator = 0.0;
    ctx->residualBytes = 0;

    ctx->calibratedFpmf = ctx->sampleRate * packetPeriodMicroframes(ctx) / 8000.0;

    // Starts at the nominal rate; each completion in the reap loop refines it.
    submitFeedbackUrb(ctx);

    LOGI("Start: rate=%d ch=%d bits=%d ring=%d slots×%dpkt fpmf=%.4f feedback=%s",
         ctx->sampleRate, ctx->channelCount, ctx->bitDepth,
         USB_AUDIO_NUM_URBS, USB_AUDIO_PACKETS_PER_URB,
         ctx->calibratedFpmf,
         ctx->feedbackInFlight ? "continuous" : "off");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioWrite(
        JNIEnv *env, jobject, jlong h, jfloatArray pcm) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || !ctx->running.load() || !pcm) return;
    if (ctx->channelCount <= 0 || ctx->bytesPerSample <= 0 || ctx->sampleRate <= 0) return;

    jint totalSamples = env->GetArrayLength(pcm);
    if (totalSamples <= 0 || totalSamples > std::numeric_limits<int32_t>::max() / ctx->bytesPerSample) {
        return;
    }
    int totalFrames = totalSamples / ctx->channelCount;
    int totalBytes = totalSamples * ctx->bytesPerSample;
    if (totalFrames <= 0 || totalBytes <= 0) return;

    if (!ensureBufferCapacity(ctx->transferBuffer, ctx->transferBufferCapacity, totalBytes)) {
        ctx->running.store(false);
        return;
    }

    struct timespec writeStart, writeEnd;
    clock_gettime(CLOCK_MONOTONIC, &writeStart);
    static std::atomic<long> writeCallCount{0};
    const long callCount = writeCallCount.fetch_add(1, std::memory_order_relaxed) + 1;

    // Convert float PCM to target bit depth
    jfloat *f = env->GetFloatArrayElements(pcm, nullptr);
    if (!f) return;
    switch (ctx->bitDepth) {
        case 16: convertFloatToInt16(f, ctx->transferBuffer, totalSamples, ctx->ditherState); break;
        case 24: convertFloatToInt24(f, ctx->transferBuffer, totalSamples, ctx->ditherState); break;
        case 32: convertFloatToInt32(f, ctx->transferBuffer, totalSamples); break;
        default: env->ReleaseFloatArrayElements(pcm, f, JNI_ABORT); return;
    }
    env->ReleaseFloatArrayElements(pcm, f, JNI_ABORT);

    // Submit converted PCM to USB pipeline (shared with raw path)
    submitPcmToUrbs(ctx, ctx->transferBuffer, totalBytes);

    ctx->framesWritten += totalFrames;

    clock_gettime(CLOCK_MONOTONIC, &writeEnd);
    long writeUs = (writeEnd.tv_sec - writeStart.tv_sec) * 1000000L +
                   (writeEnd.tv_nsec - writeStart.tv_nsec) / 1000L;
    // A write normally blocks for about as long as the audio it carries
    // (the URB ring is full, so the DAC paces us). Logging every call over
    // 10ms therefore logged EVERY write (~43 lines/s at 44.1k), burning CPU
    // and flooding the diagnostics buffer. Only report real stalls (longer
    // than twice the block's own duration plus 20ms) or a periodic heartbeat.
    const long blockUs = ctx->sampleRate > 0
            ? static_cast<long>((int64_t)totalFrames * 1000000LL / ctx->sampleRate) : 0L;
    if (writeUs > blockUs * 2 + 20000L || callCount % 2000 == 0) {
        LOGI("nativeWrite #%ld: %d samples, %ldus (%.1fms), inflight=%d",
             callCount, totalSamples, writeUs, writeUs / 1000.0, ctx->urbsInFlight);
    }

    // Periodic logging (~once per second)
    if (ctx->framesWritten % ctx->sampleRate < (int64_t)totalFrames) {
        LOGI("Write: %lld frames (~%.0f sec) inflight=%d fpmf=%.4f (%.1f Hz)",
             (long long)ctx->framesWritten, (double)ctx->framesWritten/ctx->sampleRate,
             ctx->urbsInFlight, ctx->calibratedFpmf, ctx->calibratedFpmf * 8000.0);
    }
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioStop(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return;
    ctx->running.store(false);
    LOGI("Stop: %lld frames, %d URBs in flight",
         (long long)ctx->framesWritten, ctx->urbsInFlight);
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativePump(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || !ctx->running.load()) return;
    // Reap completions while ExoPlayer is fetching the next bytes. If nobody
    // reaps during that gap, the ring stays full and the next write times out.
    for (int i = 0; i < 32 && (ctx->urbsInFlight > 0 || ctx->feedbackInFlight); i++) {
        struct usbdevfs_urb *c = nullptr;
        int ret = ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &c);
        if (ret == 0 && c != nullptr) {
            if (c == ctx->feedbackUrb) {
                handleFeedbackCompletion(ctx);
                continue;
            }
            ctx->reapIdx = (ctx->reapIdx + 1) % USB_AUDIO_NUM_URBS;
            if (ctx->urbsInFlight > 0) {
                ctx->urbsInFlight--;
            }
            continue;
        }
        break;
    }
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeFlush(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return;
    ctx->frameAccumulator = 0.0;
    ctx->residualBytes = 0;
    memset(ctx->residualBuffer, 0, sizeof(ctx->residualBuffer));
    LOGI("Flush: frameAccumulator and residual reset (framesWritten=%lld)",
         (long long)ctx->framesWritten);
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeDrainUrbs(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return 0;
    ctx->running.store(false);
    return drainAllUrbs(ctx);
}

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioDestroy(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return;
    ctx->running.store(false);

    if (ctx->urbsInFlight > 0 || ctx->feedbackInFlight) {
        drainAllUrbs(ctx);
    }

    freeRing(ctx);
    // A URB the kernel never gave back is leaked on purpose: a later reap on
    // this fd would write its completion status into freed memory.
    if (ctx->feedbackInFlight) {
        LOGW("Destroy: feedback URB still owned by the kernel; not freeing it");
    } else {
        free(ctx->feedbackUrb);
    }
    ctx->feedbackUrb = nullptr;
    free(ctx->transferBuffer);
    ctx->transferBuffer = nullptr;
    free(ctx->mergeBuffer);
    ctx->mergeBuffer = nullptr;
    LOGI("Destroy: %lld frames total", (long long)ctx->framesWritten);
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeIsRunning(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return JNI_FALSE;
    return ctx->running.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeGetFramesWritten(
        JNIEnv *, jobject, jlong h) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx) return 0;
    return (jlong)ctx->framesWritten;
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbSpeed(
        JNIEnv *, jclass, jint fd) {
    return ioctl(fd, USBDEVFS_GET_SPEED, 0);
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAttachKernelDriver(
        JNIEnv *, jclass, jint fd, jint interfaceNum) {
    LOGI("USBDEVFS_CONNECT fd=%d iface=%d", fd, interfaceNum);
    struct usbdevfs_ioctl ctrl;
    memset(&ctrl, 0, sizeof(ctrl));
    ctrl.ifno = interfaceNum;
    ctrl.ioctl_code = USBDEVFS_CONNECT;
    ctrl.data = nullptr;
    int ret = ioctl(fd, USBDEVFS_IOCTL, &ctrl);
    if (ret < 0 && errno != EBUSY) {
        LOGW("USBDEVFS_CONNECT failed iface=%d errno=%d", interfaceNum, errno);
        return ret;
    }
    LOGI("USBDEVFS_CONNECT OK iface=%d (ret=%d errno=%d)", interfaceNum, ret, errno);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbReset(
        JNIEnv *, jclass, jint fd) {
    LOGI("USBDEVFS_RESET fd=%d", fd);
    int ret = ioctl(fd, USBDEVFS_RESET, 0);
    if (ret < 0) { LOGE("RESET FAILED errno=%d", errno); return ret; }
    LOGI("RESET OK (descriptor-directed claiming handled in UsbAudioDevice.openDevice)");
    return 0;
}

} // extern "C" — pause for non-JNI functions used by native-audio-engine

// ── Integer padding (lossless, zero float) ──────────────────────────

// 16-bit → 24-bit packed: zero-fill LSB byte, copy 2 bytes
void padInt16ToInt24(const uint8_t *src, uint8_t *dst, int numSamples) {
    for (int i = 0; i < numSamples; i++) {
        dst[i * 3]     = 0;
        dst[i * 3 + 1] = src[i * 2];
        dst[i * 3 + 2] = src[i * 2 + 1];
    }
}

// 16-bit → 32-bit: shift left 16
void padInt16ToInt32(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    auto *in16 = reinterpret_cast<const int16_t *>(src);
    for (int i = 0; i < numSamples; i++) {
        out[i] = static_cast<int32_t>(static_cast<uint32_t>(static_cast<int32_t>(in16[i])) << 16);
    }
}

// int32 (24-bit sign-extended from libFLAC) → 32-bit: shift left 8
void shiftInt32From24(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    auto *in32 = reinterpret_cast<const int32_t *>(src);
    for (int i = 0; i < numSamples; i++) {
        out[i] = static_cast<int32_t>(static_cast<uint32_t>(in32[i]) << 8);
    }
}

// 24-bit packed (3 bytes/sample) → 32-bit: read 3 bytes, sign-extend, shift left 8
void padInt24ToInt32(const uint8_t *src, uint8_t *dst, int numSamples) {
    auto *out = reinterpret_cast<int32_t *>(dst);
    for (int i = 0; i < numSamples; i++) {
        uint32_t b0 = static_cast<uint32_t>(src[i * 3]);
        uint32_t b1 = static_cast<uint32_t>(src[i * 3 + 1]);
        uint32_t b2 = static_cast<uint32_t>(src[i * 3 + 2]);
        uint32_t u = (b2 << 16) | (b1 << 8) | b0;
        if (u & 0x800000) {
            u |= 0xFF000000;
        }
        out[i] = static_cast<int32_t>(u << 8);
    }
}

// 32-bit → 24-bit packed (3 bytes/sample) with rounding + TPDF dither
static void packInt32ToInt24(const uint8_t *src, uint8_t *dst, int numSamples, uint32_t &ditherState) {
    // Take the top 3 of 4 bytes (standard 32→24 scale, equivalent to /256).
    // Do NOT sniff for "right-aligned 24-bit" and take the low 3 bytes: that
    // discards the MSB of a full-scale 32-bit sample and swings level wildly.
    for (int i = 0; i < numSamples; i++) {
        int32_t s32 = 0;
        std::memcpy(&s32, src + i * 4, sizeof(s32));
        long long v = std::llround(static_cast<double>(s32) / 256.0 + tpdfDitherLsb(ditherState));
        if (v > 8388607LL) v = 8388607LL;
        if (v < -8388608LL) v = -8388608LL;
        dst[i * 3]     = static_cast<uint8_t>(v & 0xFF);
        dst[i * 3 + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
        dst[i * 3 + 2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    }
}

// 24-bit packed → 16-bit (for 16-bit-only DACs) with rounding + TPDF dither
static void packInt24ToInt16(const uint8_t *src, uint8_t *dst, int numSamples, uint32_t &ditherState) {
    auto *out = reinterpret_cast<int16_t *>(dst);
    for (int i = 0; i < numSamples; i++) {
        uint32_t u = static_cast<uint32_t>(src[i * 3]) |
                     (static_cast<uint32_t>(src[i * 3 + 1]) << 8U) |
                     (static_cast<uint32_t>(src[i * 3 + 2]) << 16U);
        if (u & 0x800000U) u |= 0xFF000000U;
        const int32_t s24 = static_cast<int32_t>(u);
        long long v = std::llround(static_cast<double>(s24) / 256.0 + tpdfDitherLsb(ditherState));
        if (v > 32767LL) v = 32767LL;
        if (v < -32768LL) v = -32768LL;
        out[i] = static_cast<int16_t>(v);
    }
}

// 32-bit → 16-bit (for 16-bit-only DACs) with rounding + TPDF dither
static void packInt32ToInt16(const uint8_t *src, uint8_t *dst, int numSamples, uint32_t &ditherState) {
    auto *out = reinterpret_cast<int16_t *>(dst);
    for (int i = 0; i < numSamples; i++) {
        int32_t s32 = 0;
        std::memcpy(&s32, src + i * 4, sizeof(s32));
        long long v = std::llround(static_cast<double>(s32) / 65536.0 + tpdfDitherLsb(ditherState));
        if (v > 32767LL) v = 32767LL;
        if (v < -32768LL) v = -32768LL;
        out[i] = static_cast<int16_t>(v);
    }
}

// ── Shared URB submission logic ─────────────────────────────────────

/**
 * Submit PCM data (already in the target bit depth) to the USB pipeline.
 * Used by both nativeUsbAudioWrite (float path) and nativeUsbAudioWriteRaw.
 */
void submitPcmToUrbs(UsbAudioContext *ctx, const uint8_t *pcmData, int totalBytes) {
    if (!ctx || !pcmData || totalBytes <= 0 || ctx->bytesPerFrame <= 0) return;

    // Prepend any residual bytes from the previous call to avoid
    // micro-discontinuities (pops) at buffer boundaries.
    const uint8_t *data = pcmData;
    int dataLen = totalBytes;

    if (ctx->residualBytes > 0 && totalBytes > 0) {
        if (ctx->residualBytes > std::numeric_limits<int32_t>::max() - totalBytes) {
            LOGE("submitPcmToUrbs: residual merge overflow (%d + %d)", ctx->residualBytes, totalBytes);
            ctx->residualBytes = 0;
            ctx->running.store(false);
            return;
        }
        dataLen = ctx->residualBytes + totalBytes;
        if (!ensureBufferCapacity(ctx->mergeBuffer, ctx->mergeBufferCapacity, dataLen)) {
            ctx->residualBytes = 0;
            ctx->running.store(false);
            return;
        }
        memcpy(ctx->mergeBuffer, ctx->residualBuffer, ctx->residualBytes);
        memcpy(ctx->mergeBuffer + ctx->residualBytes, pcmData, totalBytes);
        data = ctx->mergeBuffer;
        ctx->residualBytes = 0;
    }

    int offset = 0;
    int consecutiveReapTimeouts = 0;
    constexpr int kMaxConsecutiveReapTimeouts = 6;
    // Use calibrated fpmf from DAC's async feedback endpoint (read at start).
    // This matches the DAC's actual hardware clock instead of the nominal rate.
    double fpmf = ctx->calibratedFpmf;

    while (offset < dataLen && ctx->running.load()) {
        int pktSizes[USB_AUDIO_PACKETS_PER_URB];
        int numPackets = 0;
        int urbBytes = 0;
        const double savedAccumulator = ctx->frameAccumulator;

        for (int p = 0; p < USB_AUDIO_PACKETS_PER_URB; p++) {
            int remaining = dataLen - offset - urbBytes;
            if (remaining <= 0) break;

            ctx->frameAccumulator += fpmf;
            int frames = (int)ctx->frameAccumulator;
            ctx->frameAccumulator -= frames;
            int b = frames * ctx->bytesPerFrame;

            if (ctx->maxPacketSize > 0 && b > ctx->maxPacketSize) {
                LOGE("Packet exceeds endpoint wMaxPacketSize: bytes=%d max=%d rate=%d interval=%d",
                     b, ctx->maxPacketSize, ctx->sampleRate, ctx->dataInterval);
                ctx->running.store(false);
                break;
            }

            if (urbBytes + b > USB_AUDIO_URB_BUFFER_SIZE) {
                break;
            }

            if (b > remaining) {
                // Not enough data for a full packet — don't truncate.
                // Save remaining data for next call to avoid short ISO packets
                // that create silence microframes in the xHCI schedule.
                break;
            }

            pktSizes[p] = b;
            urbBytes += b;
            numPackets++;
        }
        if (numPackets <= 0 || urbBytes <= 0) {
            ctx->frameAccumulator = savedAccumulator;
            break;
        }

        // Never submit short URBs (< full packet count). Short URBs create
        // empty ISO microframes in the xHCI schedule — the DAC receives
        // silence for those microframes → audible click/pop.
        // Instead, roll back frameAccumulator and save leftover data for the next write() call.
        if (numPackets < USB_AUDIO_PACKETS_PER_URB) {
            ctx->frameAccumulator = savedAccumulator;
            int leftover = dataLen - offset;
            if (leftover > 0 && leftover <= (int)sizeof(ctx->residualBuffer)) {
                memcpy(ctx->residualBuffer, data + offset, leftover);
                ctx->residualBytes = leftover;
            } else if (leftover > (int)sizeof(ctx->residualBuffer)) {
                LOGW("submitPcmToUrbs: leftover %d exceeds residual capacity %zu",
                     leftover, sizeof(ctx->residualBuffer));
            }
            break;
        }

        if (ctx->urbsInFlight >= USB_AUDIO_NUM_URBS) {
            int result = reapOldestUrb(ctx, 200);
            if (result == -2) {
                // Reap timed out: retry with a longer wait instead of discarding
                // in-flight URBs, which would destroy valid audio frames.
                result = reapOldestUrb(ctx, 300);
                if (result == -2) {
                    consecutiveReapTimeouts++;
                    ctx->frameAccumulator = savedAccumulator;
                    LOGW("submitPcmToUrbs: reap timeout (%d/%d), inflight=%d",
                         consecutiveReapTimeouts, kMaxConsecutiveReapTimeouts, ctx->urbsInFlight);
                    if (consecutiveReapTimeouts >= kMaxConsecutiveReapTimeouts) {
                        LOGE("submitPcmToUrbs: reap retry cap reached, stopping stream");
                        ctx->running.store(false);
                        return;
                    }
                    usleep(1000);
                    continue;
                }
            }
            if (result < 0) {
                ctx->running.store(false);
                return;
            }
            consecutiveReapTimeouts = 0;
        }

        UrbSlot *slot = &ctx->ring[ctx->submitIdx];
        if (slot->dataLength > urbBytes) {
            memset(slot->buffer + urbBytes, 0, slot->dataLength - urbBytes);
        }
        memcpy(slot->buffer, data + offset, urbBytes);

        if (submitRingUrb(ctx, pktSizes, numPackets, urbBytes) < 0) {
            LOGE("submitPcmToUrbs: submit failed, stopping stream");
            ctx->running.store(false);
            return;
        }
        offset += urbBytes;
    }

    // Save any leftover bytes for the next call.
    // This catches sub-frame leftovers (the short-URB case is handled above).
    int leftover = dataLen - offset;
    if (leftover > 0 && leftover <= (int)sizeof(ctx->residualBuffer) && ctx->residualBytes == 0) {
        memcpy(ctx->residualBuffer, data + offset, leftover);
        ctx->residualBytes = leftover;
    } else if (leftover > (int)sizeof(ctx->residualBuffer)) {
        LOGW("submitPcmToUrbs: trailing leftover %d exceeds residual capacity %zu",
             leftover, sizeof(ctx->residualBuffer));
    }
}

// ── Raw bytes write (no float, for libFLAC integer path) ────────────

extern "C" {  // resume JNI functions

JNIEXPORT void JNICALL
Java_com_decent_usbaudio_UsbAudioStream_nativeUsbAudioWriteRaw(
        JNIEnv *env, jobject, jlong h, jbyteArray pcm, jint inputBitDepth) {
    auto *ctx = reinterpret_cast<UsbAudioContext *>(h);
    if (!ctx || !ctx->running.load() || !pcm) return;
    if (inputBitDepth < 8 || (inputBitDepth % 8) != 0 ||
        ctx->channelCount <= 0 || ctx->bytesPerSample <= 0 || ctx->sampleRate <= 0) {
        return;
    }

    jint inputBytes = env->GetArrayLength(pcm);
    if (inputBytes <= 0) return;

    int inputBps = inputBitDepth / 8;
    int totalSamples = inputBytes / inputBps;
    if (totalSamples <= 0 || totalSamples > std::numeric_limits<int32_t>::max() / ctx->bytesPerSample) {
        return;
    }
    int totalFrames = totalSamples / ctx->channelCount;
    int outputBytes = totalSamples * ctx->bytesPerSample;
    if (totalFrames <= 0 || outputBytes <= 0) return;

    if (!ensureBufferCapacity(ctx->transferBuffer, ctx->transferBufferCapacity, outputBytes)) {
        ctx->running.store(false);
        return;
    }

    jbyte *rawData = env->GetByteArrayElements(pcm, nullptr);
    if (!rawData) return;

    // Bit-depth matching: pad/pack input to DAC's bit depth (lossless integer ops)
    if (inputBitDepth == 32 && ctx->bitDepth == 32) {
        // Pass through unchanged. Do NOT sniff for "right-aligned 24-bit"
        // samples and shift them up 8 bits — that raises level ~48 dB and
        // clips/distorts. The producer must deliver correctly scaled 32-bit.
        memcpy(ctx->transferBuffer, rawData, inputBytes);
    } else if (inputBitDepth == ctx->bitDepth) {
        // Same bit depth (16->16 or 24->24): zero-copy
        memcpy(ctx->transferBuffer, rawData, inputBytes);
    } else if (inputBitDepth == 16 && ctx->bitDepth == 24) {
        padInt16ToInt24((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (inputBitDepth == 16 && ctx->bitDepth == 32) {
        padInt16ToInt32((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (inputBitDepth == 24 && ctx->bitDepth == 32) {
        // 24-bit packed (3 bytes/sample) → 32-bit: sign-extend + shift left 8
        padInt24ToInt32((uint8_t *)rawData, ctx->transferBuffer, totalSamples);
    } else if (inputBitDepth == 32 && ctx->bitDepth == 24) {
        packInt32ToInt24((uint8_t *)rawData, ctx->transferBuffer, totalSamples, ctx->ditherState);
    } else if (inputBitDepth == 24 && ctx->bitDepth == 16) {
        packInt24ToInt16((uint8_t *)rawData, ctx->transferBuffer, totalSamples, ctx->ditherState);
    } else if (inputBitDepth == 32 && ctx->bitDepth == 16) {
        packInt32ToInt16((uint8_t *)rawData, ctx->transferBuffer, totalSamples, ctx->ditherState);
    } else {
        LOGE("WriteRaw: unsupported bit-depth conversion %d → %d", inputBitDepth, ctx->bitDepth);
        env->ReleaseByteArrayElements(pcm, rawData, JNI_ABORT);
        return;
    }

    env->ReleaseByteArrayElements(pcm, rawData, JNI_ABORT);

    // Submit to USB pipeline
    submitPcmToUrbs(ctx, ctx->transferBuffer, outputBytes);

    ctx->framesWritten += totalFrames;
    if (ctx->framesWritten % ctx->sampleRate < (int64_t)totalFrames) {
        LOGI("WriteRaw: %lld frames (~%.0f sec) inflight=%d inputBits=%d fpmf=%.4f fb#%lld",
             (long long)ctx->framesWritten, (double)ctx->framesWritten/ctx->sampleRate,
             ctx->urbsInFlight, inputBitDepth, ctx->calibratedFpmf,
             (long long)g_feedbackCount.load(std::memory_order_relaxed));
    }
}

} // extern "C"
