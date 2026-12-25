// RetroVerse: copy of the game's mixed output audio for netplay hosting.
// Read from Java via com.shadowswords.shadowswords.AudioTap (JNI below).
#include <jni.h>
#include <atomic>
#include <mutex>
#include <vector>
#include <cstdint>
#include <algorithm>

namespace rvtap {
static std::mutex mtx;
static std::vector<int16_t> ring(48000 * 2);   // ~1 s stereo
static size_t head = 0, count = 0;              // in samples
static std::atomic<bool> enabled{false};
static std::atomic<int> rate{48000};

void push(const int16_t *data, int32_t frames, int32_t sampleRate) {
    if (!enabled.load(std::memory_order_relaxed)) return;
    rate.store(sampleRate, std::memory_order_relaxed);
    std::lock_guard<std::mutex> l(mtx);
    const size_t n = (size_t) frames * 2, cap = ring.size();
    for (size_t i = 0; i < n; i++) ring[(head + count + i) % cap] = data[i];
    count += n;
    if (count > cap) { head = (head + count - cap) % cap; count = cap; }
}
}

extern "C" {
JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_AudioTap_enable(JNIEnv *, jclass, jboolean on) {
    std::lock_guard<std::mutex> l(rvtap::mtx);
    rvtap::head = 0; rvtap::count = 0;
    rvtap::enabled.store(on);
}
JNIEXPORT jint JNICALL Java_com_shadowswords_shadowswords_AudioTap_rate(JNIEnv *, jclass) {
    return rvtap::rate.load();
}
// Copies up to out.length samples (interleaved stereo int16); returns samples copied.
JNIEXPORT jint JNICALL Java_com_shadowswords_shadowswords_AudioTap_read(JNIEnv *env, jclass, jshortArray out) {
    const jsize want = env->GetArrayLength(out);
    std::vector<int16_t> tmp;
    {
        std::lock_guard<std::mutex> l(rvtap::mtx);
        size_t n = std::min((size_t) want, rvtap::count) & ~(size_t) 1;
        tmp.resize(n);
        const size_t cap = rvtap::ring.size();
        for (size_t i = 0; i < n; i++) tmp[i] = rvtap::ring[(rvtap::head + i) % cap];
        rvtap::head = (rvtap::head + n) % cap; rvtap::count -= n;
    }
    if (!tmp.empty()) env->SetShortArrayRegion(out, 0, (jsize) tmp.size(), tmp.data());
    return (jint) tmp.size();
}
}
