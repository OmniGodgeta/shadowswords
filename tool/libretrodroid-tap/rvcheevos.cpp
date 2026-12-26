// RetroVerse patch 4: RetroAchievements (rcheevos rc_client) inside LibretroDroid.
// Java side: com.shadowswords.shadowswords.Cheevos. Web requests go up to Kotlin
// (Cheevos.http) and come back through httpDone; unlocks come up through
// Cheevos.onEvent. Memory is read through rc_libretro using the core's memory
// map (RETRO_ENVIRONMENT_SET_MEMORY_MAPS, captured in environment.cpp) or
// retro_get_memory_data. Softcore only (quick resume, rewind and cheats stay).
#include <jni.h>
#include <mutex>
#include <map>
#include <vector>
#include <string>
#include <cstring>
#include <android/log.h>
#include "libretro/libretro-common/include/libretro.h"
#include "rc_client.h"
#include "rc_libretro.h"

#define RVLOG(...) __android_log_print(ANDROID_LOG_INFO, "RVCheevos", __VA_ARGS__)

// environment.cpp (patch 4)
extern bool rvHasMemoryMap;
extern struct retro_memory_map rvMemoryMap;

namespace rvch {
static JavaVM *vm = nullptr;
static jclass cls = nullptr;
static jmethodID midHttp = nullptr, midEvent = nullptr, midResult = nullptr;
static rc_client_t *client = nullptr;
static std::mutex pendMtx;
struct Pending { rc_client_server_callback_t cb; void *data; };
static std::map<jlong, Pending> pending;
static jlong nextId = 1;

// Core memory, valid only while a game runs (set from step() on the GL thread).
static void *(*getData)(unsigned) = nullptr;
static size_t (*getSize)(unsigned) = nullptr;
static rc_libretro_memory_regions_t regions;
static bool memReady = false;
static std::mutex memMtx;

static JNIEnv *env() {
    JNIEnv *e = nullptr;
    if (vm->GetEnv((void **) &e, JNI_VERSION_1_6) != JNI_OK) vm->AttachCurrentThread(&e, nullptr);
    return e;
}
static jstring js(JNIEnv *e, const char *s) { return s ? e->NewStringUTF(s) : nullptr; }

static void coreInfo(uint32_t id, rc_libretro_core_memory_info_t *info) {
    info->data = getData ? (uint8_t *) getData(id) : nullptr;
    info->size = getSize ? getSize(id) : 0;
}

static uint32_t RC_CCONV readMem(uint32_t address, uint8_t *buffer, uint32_t num, rc_client_t *) {
    std::lock_guard<std::mutex> l(memMtx);
    if (!memReady) return 0;
    return rc_libretro_memory_read(&regions, address, buffer, num);
}

static void RC_CCONV serverCall(const rc_api_request_t *req, rc_client_server_callback_t cb, void *data, rc_client_t *) {
    jlong id;
    { std::lock_guard<std::mutex> l(pendMtx); id = nextId++; pending[id] = {cb, data}; }
    JNIEnv *e = env();
    jstring u = js(e, req->url), p = js(e, req->post_data), c = js(e, req->content_type);
    e->CallStaticVoidMethod(cls, midHttp, id, u, p, c);
    if (u) e->DeleteLocalRef(u);
    if (p) e->DeleteLocalRef(p);
    if (c) e->DeleteLocalRef(c);
}

static void RC_CCONV onEvent(const rc_client_event_t *ev, rc_client_t *) {
    const char *title = nullptr, *desc = nullptr, *badge = nullptr;
    int points = 0;
    switch (ev->type) {
        case RC_CLIENT_EVENT_ACHIEVEMENT_TRIGGERED:
            title = ev->achievement->title; desc = ev->achievement->description;
            badge = ev->achievement->badge_url; points = (int) ev->achievement->points;
            break;
        case RC_CLIENT_EVENT_GAME_COMPLETED: {
            const rc_client_game_t *g = rc_client_get_game_info(client);
            title = g ? g->title : ""; badge = g ? g->badge_url : nullptr;
            break;
        }
        case RC_CLIENT_EVENT_SERVER_ERROR:
            title = ev->server_error->api; desc = ev->server_error->error_message;
            break;
        case RC_CLIENT_EVENT_DISCONNECTED:
        case RC_CLIENT_EVENT_RECONNECTED:
            break;
        default:
            return;
    }
    JNIEnv *e = env();
    jstring t = js(e, title), d = js(e, desc), b = js(e, badge);
    e->CallStaticVoidMethod(cls, midEvent, (jint) ev->type, t, d, b, (jint) points);
    if (t) e->DeleteLocalRef(t);
    if (d) e->DeleteLocalRef(d);
    if (b) e->DeleteLocalRef(b);
}

static void RC_CCONV logMsg(const char *m, const rc_client_t *) { RVLOG("%s", m); }

// what: 1 = login, 2 = game load
static void RC_CCONV done(int result, const char *msg, rc_client_t *, void *ud) {
    JNIEnv *e = env();
    jstring m = js(e, msg);
    e->CallStaticVoidMethod(cls, midResult, (jint) (intptr_t) ud, (jint) result, m);
    if (m) e->DeleteLocalRef(m);
}

static void ensureClient() {
    if (client) return;
    client = rc_client_create(readMem, serverCall);
    rc_client_set_event_handler(client, onEvent);
    rc_client_enable_logging(client, RC_CLIENT_LOG_LEVEL_WARN, logMsg);
    rc_client_set_hardcore_enabled(client, 0);
}
} // namespace rvch

// Called from LibretroDroid::step() after each retro_run (GL thread, core lock held).
void rvCheevosFrame(void *(*data)(unsigned), size_t (*size)(unsigned)) {
    using namespace rvch;
    if (!client || !rc_client_is_game_loaded(client)) return;
    if (!memReady) {
        std::lock_guard<std::mutex> l(memMtx);
        getData = data; getSize = size;
        const rc_client_game_t *g = rc_client_get_game_info(client);
        memReady = rc_libretro_memory_init(&regions, rvHasMemoryMap ? &rvMemoryMap : nullptr, coreInfo, g ? g->console_id : 0) != 0;
        RVLOG("memory %s (%u bytes, map=%d)", memReady ? "ready" : "unavailable", (unsigned) regions.total_size, rvHasMemoryMap ? 1 : 0);
        if (!memReady) return;
    }
    rc_client_do_frame(client);
}

// Called from LibretroDroid::destroy(): the core is going away.
void rvCheevosCoreGone() {
    using namespace rvch;
    std::lock_guard<std::mutex> l(memMtx);
    if (memReady) rc_libretro_memory_destroy(&regions);
    memReady = false; getData = nullptr; getSize = nullptr;
}

extern "C" {
JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nInit(JNIEnv *e, jclass c, jstring ua) {
    using namespace rvch;
    if (!vm) e->GetJavaVM(&vm);
    if (!cls) {
        cls = (jclass) e->NewGlobalRef(c);
        midHttp = e->GetStaticMethodID(c, "http", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
        midEvent = e->GetStaticMethodID(c, "onEvent", "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V");
        midResult = e->GetStaticMethodID(c, "onResult", "(IILjava/lang/String;)V");
    }
    ensureClient();
}

JNIEXPORT jstring JNICALL Java_com_shadowswords_shadowswords_Cheevos_nUserAgentClause(JNIEnv *e, jclass) {
    char buf[64] = {0};
    rc_client_get_user_agent_clause(rvch::client, buf, sizeof(buf));
    return e->NewStringUTF(buf);
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nHttpDone(JNIEnv *e, jclass, jlong id, jint status, jbyteArray body) {
    using namespace rvch;
    Pending p{};
    { std::lock_guard<std::mutex> l(pendMtx); auto it = pending.find(id); if (it == pending.end()) return; p = it->second; pending.erase(it); }
    std::vector<char> buf;
    if (body) { jsize n = e->GetArrayLength(body); buf.resize(n + 1); e->GetByteArrayRegion(body, 0, n, (jbyte *) buf.data()); buf[n] = 0; buf.resize(n); }
    rc_api_server_response_t r{};
    r.body = buf.empty() ? "" : buf.data(); r.body_length = buf.size(); r.http_status_code = status;
    p.cb(&r, p.data);
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nLoginPassword(JNIEnv *e, jclass, jstring user, jstring pass) {
    const char *u = e->GetStringUTFChars(user, nullptr), *p = e->GetStringUTFChars(pass, nullptr);
    rc_client_begin_login_with_password(rvch::client, u, p, rvch::done, (void *) 1);
    e->ReleaseStringUTFChars(user, u); e->ReleaseStringUTFChars(pass, p);
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nLoginToken(JNIEnv *e, jclass, jstring user, jstring token) {
    const char *u = e->GetStringUTFChars(user, nullptr), *t = e->GetStringUTFChars(token, nullptr);
    rc_client_begin_login_with_token(rvch::client, u, t, rvch::done, (void *) 1);
    e->ReleaseStringUTFChars(user, u); e->ReleaseStringUTFChars(token, t);
}

// [display name, token, score] of the signed-in user, or null.
JNIEXPORT jobjectArray JNICALL Java_com_shadowswords_shadowswords_Cheevos_nUser(JNIEnv *e, jclass) {
    const rc_client_user_t *u = rvch::client ? rc_client_get_user_info(rvch::client) : nullptr;
    if (!u) return nullptr;
    jobjectArray a = e->NewObjectArray(4, e->FindClass("java/lang/String"), nullptr);
    e->SetObjectArrayElement(a, 0, e->NewStringUTF(u->display_name ? u->display_name : ""));
    e->SetObjectArrayElement(a, 1, e->NewStringUTF(u->token ? u->token : ""));
    e->SetObjectArrayElement(a, 2, e->NewStringUTF(std::to_string(u->score_softcore).c_str()));
    e->SetObjectArrayElement(a, 3, e->NewStringUTF(u->username ? u->username : ""));
    return a;
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nLogout(JNIEnv *, jclass) {
    if (rvch::client) rc_client_logout(rvch::client);
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nLoadGame(JNIEnv *e, jclass, jint console, jstring path) {
    const char *p = e->GetStringUTFChars(path, nullptr);
    rvCheevosCoreGone(); // a fresh memory layout for the new game
    rc_client_begin_identify_and_load_game(rvch::client, (uint32_t) console, p, nullptr, 0, rvch::done, (void *) 2);
    e->ReleaseStringUTFChars(path, p);
}

JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nUnloadGame(JNIEnv *, jclass) {
    if (rvch::client) rc_client_unload_game(rvch::client);
    rvCheevosCoreGone();
}

// [title, unlocked, total, points unlocked, points total] for the loaded game, or null.
JNIEXPORT jintArray JNICALL Java_com_shadowswords_shadowswords_Cheevos_nSummary(JNIEnv *e, jclass) {
    if (!rvch::client || !rc_client_is_game_loaded(rvch::client)) return nullptr;
    rc_client_user_game_summary_t s{};
    rc_client_get_user_game_summary(rvch::client, &s);
    jint v[4] = { (jint) s.num_unlocked_achievements, (jint) s.num_core_achievements, (jint) s.points_unlocked, (jint) s.points_core };
    jintArray a = e->NewIntArray(4);
    e->SetIntArrayRegion(a, 0, 4, v);
    return a;
}

// Keep the session alive (rich presence pings) while the game is paused.
JNIEXPORT void JNICALL Java_com_shadowswords_shadowswords_Cheevos_nIdle(JNIEnv *, jclass) {
    if (rvch::client) rc_client_idle(rvch::client);
}
}
