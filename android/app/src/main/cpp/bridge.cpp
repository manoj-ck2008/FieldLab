#include <jni.h>
#include <cstring>
#include <memory>
#include <new>
#include "fieldlab.hpp"

// One synchronous call per frozen capture. ByteBuffer storage remains owned by
// Kotlin. Copy into typed storage to avoid lifetime, alignment and aliasing faults.
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_fieldlab_probe_ProbeActivity_analyseNative(JNIEnv* env, jobject,
                                                      jobject buffer, jint count) {
    using namespace fieldlab;
    if (!buffer || count<5 || count>static_cast<jint>(capacity))return nullptr;
    const auto bytes=sizeof(Sample)*static_cast<std::size_t>(count);
    if (env->GetDirectBufferCapacity(buffer)<static_cast<jlong>(bytes))return nullptr;
    auto* data=env->GetDirectBufferAddress(buffer);
    if(!data)return nullptr;
    std::unique_ptr<Sample[]> typed(new(std::nothrow) Sample[count]);
    std::unique_ptr<Workspace> work(new(std::nothrow) Workspace);
    if(!typed||!work)return nullptr;
    std::memcpy(typed.get(),data,bytes);
    const auto r=analyse({typed.get(),static_cast<std::size_t>(count)},*work);
    if(r.gate==Gate::invalid)return nullptr;
    const jdouble values[]={static_cast<jdouble>(r.gate),r.rate_hz,r.total_uT,
        r.jitter_p99,r.max_gap_ratio,r.repeat_fraction,
        static_cast<jdouble>(r.blocks),r.gate==Gate::ok?r.fit_uT:0.0};
    auto out=env->NewDoubleArray(8);
    if(out)env->SetDoubleArrayRegion(out,0,8,values);
    return out;
}
