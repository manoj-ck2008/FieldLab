#include <jni.h>
#include <array>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include "fieldlab.hpp"

namespace {
fieldlab::BridgeStatus copy_direct_samples(
    JNIEnv* env, jobject buffer, jint count,
    std::unique_ptr<fieldlab::Sample[]>& out_samples) {
    using namespace fieldlab;
    if (!buffer) return BridgeStatus::null_buffer;
    if (count < 5 || count > static_cast<jint>(capacity)) return BridgeStatus::bad_count;
    const auto ucount = static_cast<std::size_t>(count);
    const auto bytes = sizeof(Sample) * ucount;
    const jlong cap = env->GetDirectBufferCapacity(buffer);
    if (cap < 0) return BridgeStatus::non_direct;
    if (static_cast<std::uint64_t>(cap) < static_cast<std::uint64_t>(bytes)) {
        return BridgeStatus::bad_capacity;
    }
    auto* data = env->GetDirectBufferAddress(buffer);
    if (!data) return BridgeStatus::non_direct;
    std::unique_ptr<Sample[]> typed(new (std::nothrow) Sample[ucount]);
    if (!typed) return BridgeStatus::alloc_failed;
    std::memcpy(typed.get(), data, bytes);
    out_samples = std::move(typed);
    return BridgeStatus::ok;
}

jdoubleArray make_double_array(JNIEnv* env, const jdouble* vals, jsize len) {
    jdoubleArray out = env->NewDoubleArray(len);
    if (out) env->SetDoubleArrayRegion(out, 0, len, vals);
    return out;
}
} // namespace

// Preserved v1 ABI export for ProbeActivity (exact contract frozen).
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_fieldlab_probe_ProbeActivity_analyseNative(JNIEnv* env, jobject,
                                                    jobject buffer, jint count) {
    using namespace fieldlab;
    std::unique_ptr<Sample[]> typed;
    if (copy_direct_samples(env, buffer, count, typed) != BridgeStatus::ok) return nullptr;
    std::unique_ptr<Workspace> work(new (std::nothrow) Workspace);
    if (!work) return nullptr;
    const auto r = analyse({typed.get(), static_cast<std::size_t>(count)}, *work);
    if (r.gate == Gate::invalid) return nullptr;
    const jdouble values[] = {
        static_cast<jdouble>(r.gate), r.rate_hz, r.total_uT,
        r.jitter_p99, r.max_gap_ratio, r.repeat_fraction,
        static_cast<jdouble>(r.blocks), r.gate == Gate::ok ? r.fit_uT : 0.0
    };
    return make_double_array(env, values, 8);
}

// ABI metadata query: [abiVersion, sampleBytes, offsetNs, offsetX, offsetY, offsetZ, offsetAccuracy, maxCapacity, v2Slots]
extern "C" JNIEXPORT jintArray JNICALL
Java_dev_fieldlab_probe_nativecore_NativeBridge_abiInfoNative(JNIEnv* env, jobject) {
    using namespace fieldlab;
    const jint info[] = {
        static_cast<jint>(abi_v2_version),
        static_cast<jint>(sizeof(Sample)),
        static_cast<jint>(offsetof(Sample, ns)),
        static_cast<jint>(offsetof(Sample, x)),
        static_cast<jint>(offsetof(Sample, y)),
        static_cast<jint>(offsetof(Sample, z)),
        static_cast<jint>(offsetof(Sample, accuracy)),
        static_cast<jint>(capacity),
        static_cast<jint>(abi_v2_slots)
    };
    jintArray out = env->NewIntArray(9);
    if (out) env->SetIntArrayRegion(out, 0, 9, info);
    return out;
}

// Typed v1 bridge via NativeBridge (shares exact implementation with ProbeActivity).
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_fieldlab_probe_nativecore_NativeBridge_analyseV1Native(JNIEnv* env, jobject obj,
                                                                jobject buffer, jint count) {
    return Java_dev_fieldlab_probe_ProbeActivity_analyseNative(env, obj, buffer, count);
}

// Versioned v2 magnetic analysis with explicit status, presence bitmask, quantiles and axis medians.
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_fieldlab_probe_nativecore_NativeBridge_analyseMagV2Native(
    JNIEnv* env, jobject, jint expectedVersion, jobject buffer, jint count, jboolean reuse) {
    using namespace fieldlab;
    ResultV2 r;
    if (expectedVersion != static_cast<jint>(abi_v2_version)) {
        r.status = BridgeStatus::bad_version;
        const auto encoded = encode_v2(r);
        return make_double_array(env, encoded.data(), static_cast<jsize>(encoded.size()));
    }
    std::unique_ptr<Sample[]> typed;
    const auto copyStatus = copy_direct_samples(env, buffer, count, typed);
    if (copyStatus != BridgeStatus::ok) {
        r.status = copyStatus;
        const auto encoded = encode_v2(r);
        return make_double_array(env, encoded.data(), static_cast<jsize>(encoded.size()));
    }
    std::unique_ptr<Workspace> work(new (std::nothrow) Workspace);
    if (!work) {
        r.status = BridgeStatus::alloc_failed;
        const auto encoded = encode_v2(r);
        return make_double_array(env, encoded.data(), static_cast<jsize>(encoded.size()));
    }
    r = analyse_v2({typed.get(), static_cast<std::size_t>(count)}, *work, reuse == JNI_TRUE);
    const auto encoded = encode_v2(r);
    return make_double_array(env, encoded.data(), static_cast<jsize>(encoded.size()));
}

// Quality bitmask helper returned separately to avoid precision loss in doubles if extended later.
extern "C" JNIEXPORT jint JNICALL
Java_dev_fieldlab_probe_nativecore_NativeBridge_analyseMagV2FlagsNative(
    JNIEnv* env, jobject, jint expectedVersion, jobject buffer, jint count) {
    using namespace fieldlab;
    if (expectedVersion != static_cast<jint>(abi_v2_version)) return -1;
    std::unique_ptr<Sample[]> typed;
    if (copy_direct_samples(env, buffer, count, typed) != BridgeStatus::ok) return -1;
    std::unique_ptr<Workspace> work(new (std::nothrow) Workspace);
    if (!work) return -1;
    const auto r = analyse_v2({typed.get(), static_cast<std::size_t>(count)}, *work, true);
    if (r.status != BridgeStatus::ok) return -1;
    return static_cast<jint>(r.quality_flags);
}
