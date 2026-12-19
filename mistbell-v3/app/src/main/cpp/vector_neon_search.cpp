#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <queue>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1UL << 20)
#endif
#if defined(MISTBELL_HAS_SDOT_UNIT)
namespace mistbell_vec {
int32_t dot_int8_sdot(const int8_t* a, const int8_t* b, int32_t len);
}
#endif
#endif

namespace {

constexpr int32_t kMaxDimensions = 4096;

using DotFn = int32_t (*)(const int8_t*, const int8_t*, int32_t);

int32_t dot_int8_scalar(const int8_t* a, const int8_t* b, int32_t len) {
    int32_t sum = 0;
    for (int32_t i = 0; i < len; ++i) {
        sum += static_cast<int32_t>(a[i]) * static_cast<int32_t>(b[i]);
    }
    return sum;
}

#if defined(__aarch64__)
int32_t dot_int8_neon_baseline(const int8_t* a, const int8_t* b, int32_t len) {
    int32x4_t acc0 = vdupq_n_s32(0);
    int32x4_t acc1 = vdupq_n_s32(0);
    int32_t i = 0;
    for (; i + 16 <= len; i += 16) {
        int8x16_t va = vld1q_s8(a + i);
        int8x16_t vb = vld1q_s8(b + i);
        int16x8_t lo = vmull_s8(vget_low_s8(va), vget_low_s8(vb));
        int16x8_t hi = vmull_s8(vget_high_s8(va), vget_high_s8(vb));
        acc0 = vpadalq_s16(acc0, lo);
        acc1 = vpadalq_s16(acc1, hi);
    }
    int32_t sum = vaddvq_s32(vaddq_s32(acc0, acc1));
    for (; i < len; ++i) {
        sum += static_cast<int32_t>(a[i]) * static_cast<int32_t>(b[i]);
    }
    return sum;
}
#endif

#if defined(__aarch64__) && defined(MISTBELL_HAS_SDOT_UNIT)
bool detect_arm64_dotprod() {
    static const bool kHasDotProd = (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) != 0;
    return kHasDotProd;
}
#else
bool detect_arm64_dotprod() { return false; }
#endif

inline float read_be_float(const uint8_t* ptr) {
    uint32_t raw;
    std::memcpy(&raw, ptr, sizeof(uint32_t));
#if defined(__BYTE_ORDER__) && (__BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__)
    raw = __builtin_bswap32(raw);
#endif
    float value;
    std::memcpy(&value, &raw, sizeof(float));
    return value;
}

inline double clamp_cosine(double value) {
    if (value < -1.0) return -1.0;
    if (value > 1.0) return 1.0;
    return value;
}

struct Candidate {
    int32_t index;
    double score;
};

// Keeps the WORST candidate (lowest score, or largest index on tie) at heap.top().
struct BetterFirst {
    bool operator()(const Candidate& a, const Candidate& b) const {
        if (a.score != b.score) return a.score > b.score;
        return a.index < b.index;
    }
};

inline bool is_better(const Candidate& incoming, const Candidate& worst) {
    return incoming.score > worst.score ||
           (incoming.score == worst.score && incoming.index < worst.index);
}

inline bool range_fits(int64_t offset, int64_t bytes, int64_t capacity) {
    return offset >= 0 && bytes >= 0 && offset <= capacity && bytes <= capacity - offset;
}

jintArray heap_to_jint_array(
    JNIEnv* env,
    std::priority_queue<Candidate, std::vector<Candidate>, BetterFirst>& heap) {
    const jsize out_size = static_cast<jsize>(heap.size());
    std::vector<jint> out(static_cast<size_t>(out_size));
    for (jsize i = out_size - 1; i >= 0; --i) {
        out[static_cast<size_t>(i)] = static_cast<jint>(heap.top().index);
        heap.pop();
    }
    jintArray result = env->NewIntArray(out_size);
    if (result != nullptr && out_size > 0) {
        env->SetIntArrayRegion(result, 0, out_size, out.data());
    }
    return result;
}

template <DotFn dot_fn>
void scan_coarse_loop(
    int32_t count,
    int32_t coarse_dims,
    const int8_t* coarse_bytes,
    const uint8_t* coarse_norms,
    const int8_t* query_coarse,
    double inv_query_coarse_norm,
    int32_t heap_limit,
    std::priority_queue<Candidate, std::vector<Candidate>, BetterFirst>& heap) {
    for (int32_t index = 0; index < count; ++index) {
        const double c_norm = static_cast<double>(read_be_float(coarse_norms + index * 4));
        if (!std::isfinite(c_norm) || !(c_norm > 0.0)) continue;
        const int32_t dot = dot_fn(
            query_coarse,
            coarse_bytes + static_cast<size_t>(index) * static_cast<size_t>(coarse_dims),
            coarse_dims);
        const double score = clamp_cosine((static_cast<double>(dot) * inv_query_coarse_norm) / c_norm);
        if (!std::isfinite(score)) continue;
        const Candidate cand{index, score};
        if (static_cast<int32_t>(heap.size()) < heap_limit) {
            heap.push(cand);
        } else if (is_better(cand, heap.top())) {
            heap.pop();
            heap.push(cand);
        }
    }
}

template <DotFn dot_fn>
void scan_full_loop(
    int32_t count,
    int32_t coarse_dims,
    int32_t tail_dims,
    const int8_t* coarse_bytes,
    const uint8_t* coarse_scales,
    const uint8_t* coarse_norms,
    const int8_t* tail_bytes,
    const uint8_t* tail_scales,
    const uint8_t* tail_norms,
    const int8_t* query_coarse,
    double query_coarse_scale,
    const int8_t* query_tail,
    double query_tail_scale,
    double inv_query_norm,
    int32_t heap_limit,
    std::priority_queue<Candidate, std::vector<Candidate>, BetterFirst>& heap) {
    for (int32_t index = 0; index < count; ++index) {
        const double c_scale = static_cast<double>(read_be_float(coarse_scales + index * 4));
        const double c_norm = static_cast<double>(read_be_float(coarse_norms + index * 4));
        if (!std::isfinite(c_scale) || !std::isfinite(c_norm)) continue;
        const double c_part = c_scale * c_norm;
        double full_norm = c_part;
        double t_scale = 1.0;
        if (tail_dims > 0) {
            t_scale = static_cast<double>(read_be_float(tail_scales + index * 4));
            const double t_norm = static_cast<double>(read_be_float(tail_norms + index * 4));
            if (!std::isfinite(t_scale) || !std::isfinite(t_norm)) continue;
            const double t_part = t_scale * t_norm;
            full_norm = std::sqrt(c_part * c_part + t_part * t_part);
        }
        if (!std::isfinite(full_norm) || !(full_norm > 0.0)) continue;

        double dot = 0.0;
        if (query_coarse_scale > 0.0) {
            const int32_t c_dot = dot_fn(
                query_coarse,
                coarse_bytes + static_cast<size_t>(index) * static_cast<size_t>(coarse_dims),
                coarse_dims);
            dot += query_coarse_scale * c_scale * static_cast<double>(c_dot);
        }
        if (tail_dims > 0 && query_tail_scale > 0.0) {
            const int32_t t_dot = dot_fn(
                query_tail,
                tail_bytes + static_cast<size_t>(index) * static_cast<size_t>(tail_dims),
                tail_dims);
            dot += query_tail_scale * t_scale * static_cast<double>(t_dot);
        }

        const double score = clamp_cosine((dot * inv_query_norm) / full_norm);
        if (!std::isfinite(score)) continue;
        const Candidate cand{index, score};
        if (static_cast<int32_t>(heap.size()) < heap_limit) {
            heap.push(cand);
        } else if (is_better(cand, heap.top())) {
            heap.pop();
            heap.push(cand);
        }
    }
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_mistbell_tavern_v3_core_memory_NativeVectorKernel_nativeHasDotProd(
    JNIEnv*,
    jclass) {
    return detect_arm64_dotprod() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_mistbell_tavern_v3_core_memory_NativeVectorKernel_nativeCoarseInt8TopK(
    JNIEnv* env,
    jclass,
    jobject mapped_buffer,
    jint count,
    jint coarse_dims,
    jint coarse_bytes_offset,
    jint coarse_norms_offset,
    jbyteArray query_coarse_arr,
    jdouble query_coarse_norm,
    jint capacity) {
    if (mapped_buffer == nullptr || query_coarse_arr == nullptr ||
        count <= 0 || capacity <= 0 || coarse_dims <= 0 || coarse_dims > kMaxDimensions ||
        !std::isfinite(query_coarse_norm) || !(query_coarse_norm > 0.0)) {
        return nullptr;
    }

    const auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(mapped_buffer));
    const int64_t buf_cap = static_cast<int64_t>(env->GetDirectBufferCapacity(mapped_buffer));
    if (base == nullptr || buf_cap <= 0) return nullptr;
    if (!range_fits(coarse_bytes_offset, static_cast<int64_t>(count) * coarse_dims, buf_cap) ||
        !range_fits(coarse_norms_offset, static_cast<int64_t>(count) * 4, buf_cap)) {
        return nullptr;
    }
    if (env->GetArrayLength(query_coarse_arr) < coarse_dims) return nullptr;

    std::vector<int8_t> query_coarse(static_cast<size_t>(coarse_dims));
    env->GetByteArrayRegion(
        query_coarse_arr,
        0,
        coarse_dims,
        reinterpret_cast<jbyte*>(query_coarse.data()));
    if (env->ExceptionCheck()) return nullptr;

    const int8_t* coarse_bytes = reinterpret_cast<const int8_t*>(base + coarse_bytes_offset);
    const uint8_t* coarse_norms = base + coarse_norms_offset;
    const int32_t heap_limit = std::min(count, capacity);

    std::vector<Candidate> storage;
    storage.reserve(static_cast<size_t>(heap_limit) + 1);
    std::priority_queue<Candidate, std::vector<Candidate>, BetterFirst> heap(
        BetterFirst(),
        std::move(storage));

    const double inv_query_coarse_norm = 1.0 / query_coarse_norm;
#if defined(__aarch64__) && defined(MISTBELL_HAS_SDOT_UNIT)
    if (detect_arm64_dotprod()) {
        scan_coarse_loop<&mistbell_vec::dot_int8_sdot>(
            count, coarse_dims, coarse_bytes, coarse_norms, query_coarse.data(),
            inv_query_coarse_norm, heap_limit, heap);
    } else {
        scan_coarse_loop<&dot_int8_neon_baseline>(
            count, coarse_dims, coarse_bytes, coarse_norms, query_coarse.data(),
            inv_query_coarse_norm, heap_limit, heap);
    }
#elif defined(__aarch64__)
    scan_coarse_loop<&dot_int8_neon_baseline>(
        count, coarse_dims, coarse_bytes, coarse_norms, query_coarse.data(),
        inv_query_coarse_norm, heap_limit, heap);
#else
    scan_coarse_loop<&dot_int8_scalar>(
        count, coarse_dims, coarse_bytes, coarse_norms, query_coarse.data(),
        inv_query_coarse_norm, heap_limit, heap);
#endif
    return heap_to_jint_array(env, heap);
}

JNIEXPORT jintArray JNICALL
Java_com_mistbell_tavern_v3_core_memory_NativeVectorKernel_nativeFullInt8TopK(
    JNIEnv* env,
    jclass,
    jobject mapped_buffer,
    jint count,
    jint coarse_dims,
    jint tail_dims,
    jint coarse_bytes_offset,
    jint coarse_scales_offset,
    jint coarse_norms_offset,
    jint tail_bytes_offset,
    jint tail_scales_offset,
    jint tail_norms_offset,
    jbyteArray query_coarse_arr,
    jdouble query_coarse_scale,
    jbyteArray query_tail_arr,
    jdouble query_tail_scale,
    jdouble query_norm,
    jint capacity) {
    if (mapped_buffer == nullptr || query_coarse_arr == nullptr ||
        count <= 0 || capacity <= 0 ||
        coarse_dims <= 0 || coarse_dims > kMaxDimensions ||
        tail_dims < 0 || tail_dims > kMaxDimensions ||
        !std::isfinite(query_norm) || !(query_norm > 0.0) ||
        !std::isfinite(query_coarse_scale) || !std::isfinite(query_tail_scale)) {
        return nullptr;
    }

    const auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(mapped_buffer));
    const int64_t buf_cap = static_cast<int64_t>(env->GetDirectBufferCapacity(mapped_buffer));
    if (base == nullptr || buf_cap <= 0) return nullptr;

    const int64_t float_bytes = static_cast<int64_t>(count) * 4;
    if (!range_fits(coarse_bytes_offset, static_cast<int64_t>(count) * coarse_dims, buf_cap) ||
        !range_fits(coarse_scales_offset, float_bytes, buf_cap) ||
        !range_fits(coarse_norms_offset, float_bytes, buf_cap)) {
        return nullptr;
    }
    if (tail_dims > 0) {
        if (query_tail_arr == nullptr || env->GetArrayLength(query_tail_arr) < tail_dims) return nullptr;
        if (!range_fits(tail_bytes_offset, static_cast<int64_t>(count) * tail_dims, buf_cap) ||
            !range_fits(tail_scales_offset, float_bytes, buf_cap) ||
            !range_fits(tail_norms_offset, float_bytes, buf_cap)) {
            return nullptr;
        }
    }
    if (env->GetArrayLength(query_coarse_arr) < coarse_dims) return nullptr;

    std::vector<int8_t> query_coarse(static_cast<size_t>(coarse_dims));
    env->GetByteArrayRegion(
        query_coarse_arr,
        0,
        coarse_dims,
        reinterpret_cast<jbyte*>(query_coarse.data()));
    std::vector<int8_t> query_tail(static_cast<size_t>(tail_dims));
    if (tail_dims > 0) {
        env->GetByteArrayRegion(
            query_tail_arr,
            0,
            tail_dims,
            reinterpret_cast<jbyte*>(query_tail.data()));
    }
    if (env->ExceptionCheck()) return nullptr;

    const int8_t* coarse_bytes = reinterpret_cast<const int8_t*>(base + coarse_bytes_offset);
    const uint8_t* coarse_scales = base + coarse_scales_offset;
    const uint8_t* coarse_norms = base + coarse_norms_offset;
    const int8_t* tail_bytes = tail_dims > 0 ? reinterpret_cast<const int8_t*>(base + tail_bytes_offset) : nullptr;
    const uint8_t* tail_scales = tail_dims > 0 ? (base + tail_scales_offset) : nullptr;
    const uint8_t* tail_norms = tail_dims > 0 ? (base + tail_norms_offset) : nullptr;

    const int32_t heap_limit = std::min(count, capacity);

    std::vector<Candidate> storage;
    storage.reserve(static_cast<size_t>(heap_limit) + 1);
    std::priority_queue<Candidate, std::vector<Candidate>, BetterFirst> heap(
        BetterFirst(),
        std::move(storage));

    const double inv_query_norm = 1.0 / query_norm;
#if defined(__aarch64__) && defined(MISTBELL_HAS_SDOT_UNIT)
    if (detect_arm64_dotprod()) {
        scan_full_loop<&mistbell_vec::dot_int8_sdot>(
            count, coarse_dims, tail_dims, coarse_bytes, coarse_scales, coarse_norms,
            tail_bytes, tail_scales, tail_norms, query_coarse.data(), query_coarse_scale,
            query_tail.data(), query_tail_scale, inv_query_norm, heap_limit, heap);
    } else {
        scan_full_loop<&dot_int8_neon_baseline>(
            count, coarse_dims, tail_dims, coarse_bytes, coarse_scales, coarse_norms,
            tail_bytes, tail_scales, tail_norms, query_coarse.data(), query_coarse_scale,
            query_tail.data(), query_tail_scale, inv_query_norm, heap_limit, heap);
    }
#elif defined(__aarch64__)
    scan_full_loop<&dot_int8_neon_baseline>(
        count, coarse_dims, tail_dims, coarse_bytes, coarse_scales, coarse_norms,
        tail_bytes, tail_scales, tail_norms, query_coarse.data(), query_coarse_scale,
        query_tail.data(), query_tail_scale, inv_query_norm, heap_limit, heap);
#else
    scan_full_loop<&dot_int8_scalar>(
        count, coarse_dims, tail_dims, coarse_bytes, coarse_scales, coarse_norms,
        tail_bytes, tail_scales, tail_norms, query_coarse.data(), query_coarse_scale,
        query_tail.data(), query_tail_scale, inv_query_norm, heap_limit, heap);
#endif
    return heap_to_jint_array(env, heap);
}

}  // extern "C"
