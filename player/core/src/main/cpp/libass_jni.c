#include <jni.h>
#include <android/bitmap.h>
#include <android/font.h>
#include <android/font_matcher.h>
#include <android/log.h>
#include <ass/ass.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "ass_rgba_blend.h"

#define LOG_TAG "LibassJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)

#define SPATIALFIN_LIBASS_ABI_VERSION 2

// Cached lightweight Latin Roboto system font files (total < 3 MB) discovered once per process.
#define MAX_LATIN_FONTS 6
#define MAX_LATIN_TOTAL_BYTES (3 * 1024 * 1024)

typedef struct {
    char name[64];
    char *data;
    size_t size;
} CachedLatinFont;

static pthread_once_t g_latin_fonts_once = PTHREAD_ONCE_INIT;
static CachedLatinFont g_latin_fonts[MAX_LATIN_FONTS];
static int g_latin_font_count = 0;

static bool read_file_bounded(const char *path, size_t max_bytes, char **out_buf, size_t *out_size) {
    FILE *fp = fopen(path, "rb");
    if (!fp) return false;
    if (fseek(fp, 0, SEEK_END) != 0) {
        fclose(fp);
        return false;
    }
    long len = ftell(fp);
    if (len <= 0 || (size_t)len > max_bytes) {
        fclose(fp);
        return false;
    }
    rewind(fp);
    char *buf = (char *)malloc((size_t)len);
    if (!buf) {
        fclose(fp);
        return false;
    }
    size_t n = fread(buf, 1, (size_t)len, fp);
    fclose(fp);
    if (n != (size_t)len) {
        free(buf);
        return false;
    }
    *out_buf = buf;
    *out_size = n;
    return true;
}

static bool has_latin_path(const char *paths[], int count, const char *candidate) {
    for (int i = 0; i < count; i++) {
        if (strcmp(paths[i], candidate) == 0) return true;
    }
    return false;
}

static void init_latin_system_fonts(void) {
    const char *found_paths[MAX_LATIN_FONTS];
    char path_storage[MAX_LATIN_FONTS][256];
    int path_count = 0;

    // Query Android NDK AFontMatcher for normal/bold/italic Latin sans-serif weights.
    const uint16_t probe[1] = {'A'};
    const uint16_t weights[4] = {400, 700, 400, 700};
    const bool italics[4] = {false, false, true, true};

    AFontMatcher *matcher = AFontMatcher_create();
    if (matcher) {
        AFontMatcher_setLocales(matcher, "en-US");
        for (int i = 0; i < 4 && path_count < MAX_LATIN_FONTS; i++) {
            AFontMatcher_setStyle(matcher, weights[i], italics[i]);
            AFont *font = AFontMatcher_match(matcher, "sans-serif", probe, 1, NULL);
            if (font) {
                const char *fpath = AFont_getFontFilePath(font);
                if (fpath && fpath[0] && strlen(fpath) < sizeof(path_storage[0]) &&
                    !has_latin_path(found_paths, path_count, fpath)) {
                    strncpy(path_storage[path_count], fpath, sizeof(path_storage[0]) - 1);
                    path_storage[path_count][sizeof(path_storage[0]) - 1] = '\0';
                    found_paths[path_count] = path_storage[path_count];
                    path_count++;
                }
                AFont_close(font);
            }
        }
        AFontMatcher_destroy(matcher);
    }

    // Supplement with RobotoStatic-Regular if present and still under budget.
    const char *static_candidates[] = {
        "/system/fonts/RobotoStatic-Regular.ttf",
        "/system/fonts/Roboto-Regular.ttf",
    };
    for (size_t i = 0; i < sizeof(static_candidates) / sizeof(static_candidates[0]) && path_count < MAX_LATIN_FONTS; i++) {
        if (access(static_candidates[i], R_OK) == 0 &&
            !has_latin_path(found_paths, path_count, static_candidates[i])) {
            strncpy(path_storage[path_count], static_candidates[i], sizeof(path_storage[0]) - 1);
            path_storage[path_count][sizeof(path_storage[0]) - 1] = '\0';
            found_paths[path_count] = path_storage[path_count];
            path_count++;
        }
    }

    size_t total_bytes = 0;
    for (int i = 0; i < path_count && g_latin_font_count < MAX_LATIN_FONTS; i++) {
        size_t remaining = MAX_LATIN_TOTAL_BYTES - total_bytes;
        if (remaining < 4096) break;
        char *buf = NULL;
        size_t sz = 0;
        if (read_file_bounded(found_paths[i], remaining, &buf, &sz)) {
            const char *base = strrchr(found_paths[i], '/');
            base = base ? base + 1 : found_paths[i];
            snprintf(g_latin_fonts[g_latin_font_count].name,
                     sizeof(g_latin_fonts[g_latin_font_count].name), "%s", base);
            g_latin_fonts[g_latin_font_count].data = buf;
            g_latin_fonts[g_latin_font_count].size = sz;
            total_bytes += sz;
            g_latin_font_count++;
        }
    }
    LOGI("init_latin_system_fonts: cached %d lightweight Latin fonts (%zu bytes)", g_latin_font_count, total_bytes);
}

static void register_cached_latin_fonts(ASS_Library *library) {
    pthread_once(&g_latin_fonts_once, init_latin_system_fonts);
    for (int i = 0; i < g_latin_font_count; i++) {
        ass_add_font(library, g_latin_fonts[i].name, g_latin_fonts[i].data, (int)g_latin_fonts[i].size);
    }
}

static uint16_t probe_char_for_language(const char *lang) {
    if (!lang || !lang[0]) return 'A';
    if (strncmp(lang, "ja", 2) == 0 || strncmp(lang, "jp", 2) == 0) return 0x3042; // あ
    if (strncmp(lang, "zh", 2) == 0 || strncmp(lang, "cmn", 3) == 0 || strncmp(lang, "yue", 3) == 0) return 0x4E2D; // 中
    if (strncmp(lang, "ko", 2) == 0) return 0xAC00; // 가
    if (strncmp(lang, "ar", 2) == 0 || strncmp(lang, "fa", 2) == 0 || strncmp(lang, "ur", 2) == 0) return 0x0627; // ا
    if (strncmp(lang, "he", 2) == 0 || strncmp(lang, "iw", 2) == 0) return 0x05D0; // א
    if (strncmp(lang, "th", 2) == 0) return 0x0E01; // ก
    if (strncmp(lang, "hi", 2) == 0 || strncmp(lang, "mr", 2) == 0 || strncmp(lang, "ne", 2) == 0) return 0x0905; // अ
    if (strncmp(lang, "bn", 2) == 0) return 0x0985; // অ
    if (strncmp(lang, "ta", 2) == 0) return 0x0B85; // அ
    if (strncmp(lang, "ru", 2) == 0 || strncmp(lang, "uk", 2) == 0 || strncmp(lang, "bg", 2) == 0) return 0x0410; // А
    if (strncmp(lang, "el", 2) == 0) return 0x0391; // Α
    return 'A';
}

static void resolve_default_font_path(const char *lang, char *out_path, size_t out_cap) {
    out_path[0] = '\0';
    AFontMatcher *matcher = AFontMatcher_create();
    if (matcher) {
        if (lang && lang[0] && strcmp(lang, "und") != 0) {
            AFontMatcher_setLocales(matcher, lang);
        } else {
            AFontMatcher_setLocales(matcher, "en-US");
        }
        AFontMatcher_setStyle(matcher, 400, false);
        uint16_t probe[1] = { probe_char_for_language(lang) };
        AFont *font = AFontMatcher_match(matcher, "sans-serif", probe, 1, NULL);
        if (font) {
            const char *fpath = AFont_getFontFilePath(font);
            if (fpath && fpath[0] && access(fpath, R_OK) == 0) {
                snprintf(out_path, out_cap, "%s", fpath);
            }
            AFont_close(font);
        }
        AFontMatcher_destroy(matcher);
    }

    if (out_path[0] == '\0') {
        const char *fallbacks[] = {
            "/system/fonts/Roboto-Regular.ttf",
            "/system/fonts/NotoSansCJK-Regular.ttc",
            "/system/fonts/DroidSans.ttf",
        };
        for (size_t i = 0; i < sizeof(fallbacks) / sizeof(fallbacks[0]); i++) {
            if (access(fallbacks[i], R_OK) == 0) {
                snprintf(out_path, out_cap, "%s", fallbacks[i]);
                break;
            }
        }
    }
}

typedef struct {
    ASS_Library  *library;
    ASS_Renderer *renderer;
    ASS_Track    *track;
    int           frame_w;
    int           frame_h;
    int           has_cached_frame;
    atomic_int    error_count;
} LibassContext;

static void libass_msg_cb(int level, const char *fmt, va_list args, void *data) {
    LibassContext *ctx = (LibassContext *)data;
    if (level <= 2 && ctx) {
        atomic_fetch_add_explicit(&ctx->error_count, 1, memory_order_relaxed);
    }
    if (level > 5) return;
    char buf[512];
    vsnprintf(buf, sizeof(buf), fmt, args);
    __android_log_print(level <= 2 ? ANDROID_LOG_WARN : ANDROID_LOG_INFO, "LibassCore", "%s", buf);
}

JNIEXPORT jint JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeGetAbiVersion(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return SPATIALFIN_LIBASS_ABI_VERSION;
}

JNIEXPORT jlong JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeInit(JNIEnv *env, jobject thiz, jint width, jint height) {
    (void)env;
    (void)thiz;
    if (width <= 0 || height <= 0) return 0;

    LibassContext *ctx = (LibassContext *)calloc(1, sizeof(LibassContext));
    if (!ctx) return 0;
    atomic_init(&ctx->error_count, 0);

    ctx->library = ass_library_init();
    if (!ctx->library) {
        free(ctx);
        return 0;
    }
    ass_set_message_cb(ctx->library, libass_msg_cb, ctx);

    ctx->renderer = ass_renderer_init(ctx->library);
    if (!ctx->renderer) {
        ass_library_done(ctx->library);
        free(ctx);
        return 0;
    }

    ass_set_frame_size(ctx->renderer, width, height);
    ass_set_storage_size(ctx->renderer, width, height);
    ass_set_hinting(ctx->renderer, ASS_HINTING_LIGHT);
    ass_set_shaper(ctx->renderer, ASS_SHAPING_COMPLEX);

    register_cached_latin_fonts(ctx->library);

    char default_font[256];
    resolve_default_font_path("en-US", default_font, sizeof(default_font));
    const char *fallback = default_font[0] ? default_font : NULL;
    LOGI("nativeInit: frame=%dx%d abi=%d fallback=%s",
         width, height, SPATIALFIN_LIBASS_ABI_VERSION, fallback ? fallback : "(none)");
    ass_set_fonts(ctx->renderer, fallback, "Roboto", ASS_FONTPROVIDER_NONE, NULL, 1);

    ctx->frame_w = width;
    ctx->frame_h = height;
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeAddFont(JNIEnv *env, jobject thiz, jlong ctx_ptr, jstring name, jbyteArray data) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->library || !name || !data) return;

    const char *font_name = (*env)->GetStringUTFChars(env, name, NULL);
    if (!font_name) return;
    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) {
        (*env)->ReleaseStringUTFChars(env, name, font_name);
        return;
    }
    jbyte *font_data = (*env)->GetByteArrayElements(env, data, NULL);
    if (font_data) {
        ass_add_font(ctx->library, (char *)font_name, (char *)font_data, (int)len);
        (*env)->ReleaseByteArrayElements(env, data, font_data, JNI_ABORT);
    }
    (*env)->ReleaseStringUTFChars(env, name, font_name);
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeClearEpisodeFonts(JNIEnv *env, jobject thiz, jlong ctx_ptr) {
    (void)env;
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->library) return;

    ass_clear_fonts(ctx->library);
    register_cached_latin_fonts(ctx->library);
    ctx->has_cached_frame = 0;
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeReloadFonts(
    JNIEnv *env,
    jobject thiz,
    jlong ctx_ptr,
    jstring family,
    jstring languageTag
) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->renderer) return;

    const char *family_name = family ? (*env)->GetStringUTFChars(env, family, NULL) : NULL;
    const char *lang_tag = languageTag ? (*env)->GetStringUTFChars(env, languageTag, NULL) : NULL;

    char default_font[256];
    resolve_default_font_path(lang_tag ? lang_tag : "en-US", default_font, sizeof(default_font));
    const char *fallback = default_font[0] ? default_font : NULL;
    const char *effective_family = (family_name && family_name[0]) ? family_name : "Roboto";

    LOGI("nativeReloadFonts: family=%s lang=%s fallback=%s",
         effective_family, lang_tag ? lang_tag : "und", fallback ? fallback : "(none)");
    ass_set_fonts(ctx->renderer, fallback, effective_family, ASS_FONTPROVIDER_NONE, NULL, 1);
    ctx->has_cached_frame = 0;

    if (lang_tag) (*env)->ReleaseStringUTFChars(env, languageTag, lang_tag);
    if (family_name) (*env)->ReleaseStringUTFChars(env, family, family_name);
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeSetDefaultFamily(JNIEnv *env, jobject thiz, jlong ctx_ptr, jstring family) {
    Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeReloadFonts(env, thiz, ctx_ptr, family, NULL);
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeLoadAssFile(JNIEnv *env, jobject thiz, jlong ctx_ptr, jstring path) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->library || !path) return;

    const char *file_path = (*env)->GetStringUTFChars(env, path, NULL);
    if (!file_path) return;

    ASS_Track *new_track = ass_read_file(ctx->library, (char *)file_path, NULL);
    if (new_track) {
        if (ctx->track) ass_free_track(ctx->track);
        ctx->track = new_track;
        ctx->has_cached_frame = 0;
        LOGI("nativeLoadAssFile: loaded styles=%d events=%d", new_track->n_styles, new_track->n_events);
    } else {
        LOGE("nativeLoadAssFile: ass_read_file returned NULL");
    }

    (*env)->ReleaseStringUTFChars(env, path, file_path);
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeSetTrackData(JNIEnv *env, jobject thiz, jlong ctx_ptr, jbyteArray codecPrivate) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->library) return;

    if (ctx->track) {
        ass_free_track(ctx->track);
    }
    ctx->track = ass_new_track(ctx->library);
    ctx->has_cached_frame = 0;
    if (!ctx->track) return;

    if (codecPrivate) {
        jsize len = (*env)->GetArrayLength(env, codecPrivate);
        if (len > 0) {
            jbyte *data = (*env)->GetByteArrayElements(env, codecPrivate, NULL);
            if (data) {
                LOGI("nativeSetTrackData: codec_private=%d bytes", (int)len);
                ass_process_codec_private(ctx->track, (char *)data, (int)len);
                (*env)->ReleaseByteArrayElements(env, codecPrivate, data, JNI_ABORT);
            }
        }
    }
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeProcessChunk(JNIEnv *env, jobject thiz, jlong ctx_ptr, jbyteArray data, jlong startMs, jlong durationMs) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->track || !data) return;

    jsize len = (*env)->GetArrayLength(env, data);
    if (len <= 0) return;
    jbyte *chunk_data = (*env)->GetByteArrayElements(env, data, NULL);
    if (!chunk_data) return;

    ass_process_chunk(ctx->track, (char *)chunk_data, (int)len, startMs, durationMs);
    (*env)->ReleaseByteArrayElements(env, data, chunk_data, JNI_ABORT);
}

JNIEXPORT jintArray JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeRenderToBitmap(
    JNIEnv *env,
    jobject thiz,
    jlong ctx_ptr,
    jlong timeMs,
    jobject bitmap,
    jboolean forceRedraw
) {
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->renderer || !ctx->track || !bitmap) return NULL;

    int changed = 0;
    ASS_Image *img = ass_render_frame(ctx->renderer, ctx->track, timeMs, &changed);

    // Early-out BEFORE AndroidBitmap_lockPixels so Kotlin does not advance fallbackBitmapPool.
    if (changed == 0 && ctx->has_cached_frame && !forceRedraw) {
        return NULL;
    }

    if (img == NULL) {
        ctx->has_cached_frame = 0;
        jintArray result = (*env)->NewIntArray(env, 5);
        if (!result) return NULL;
        jint res[5] = {0, 0, 0, 0, 0};
        (*env)->SetIntArrayRegion(env, result, 0, 5, res);
        return result;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("nativeRenderToBitmap: AndroidBitmap_getInfo failed");
        return NULL;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width == 0 || info.height == 0 ||
        info.stride < info.width * 4u) {
        LOGE("nativeRenderToBitmap: invalid bitmap format=%d %ux%u stride=%u",
             info.format, info.width, info.height, info.stride);
        return NULL;
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        LOGE("nativeRenderToBitmap: AndroidBitmap_lockPixels failed");
        return NULL;
    }

    int dst_w = (int)info.width;
    int dst_h = (int)info.height;
    size_t stride_bytes = (size_t)info.stride;
    memset(pixels, 0, (size_t)dst_h * stride_bytes);

    int dirty_x1 = dst_w;
    int dirty_y1 = dst_h;
    int dirty_x2 = 0;
    int dirty_y2 = 0;
    int has_content = 0;

    ASS_Image *cur = img;
    while (cur) {
        AssBlendImage blend = {
            .w = cur->w,
            .h = cur->h,
            .stride = cur->stride,
            .bitmap = cur->bitmap,
            .color = cur->color,
            .dst_x = cur->dst_x,
            .dst_y = cur->dst_y,
        };
        ass_blend_image_rgba8888(
            &blend,
            (uint8_t *)pixels,
            dst_w,
            dst_h,
            stride_bytes,
            &dirty_x1,
            &dirty_y1,
            &dirty_x2,
            &dirty_y2,
            &has_content
        );
        cur = cur->next;
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    ctx->has_cached_frame = has_content;

    jintArray result = (*env)->NewIntArray(env, 5);
    if (!result) return NULL;
    jint res[5];
    res[0] = has_content ? 1 : 0;
    res[1] = has_content ? dirty_x1 : 0;
    res[2] = has_content ? dirty_y1 : 0;
    res[3] = (has_content && dirty_x2 > dirty_x1) ? (dirty_x2 - dirty_x1) : 0;
    res[4] = (has_content && dirty_y2 > dirty_y1) ? (dirty_y2 - dirty_y1) : 0;
    (*env)->SetIntArrayRegion(env, result, 0, 5, res);
    return result;
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeResize(JNIEnv *env, jobject thiz, jlong ctx_ptr, jint width, jint height, jint storageW, jint storageH) {
    (void)env;
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx || !ctx->renderer || width <= 0 || height <= 0) return;

    ctx->frame_w = width;
    ctx->frame_h = height;
    ass_set_frame_size(ctx->renderer, width, height);
    if (storageW > 0 && storageH > 0) {
        ass_set_storage_size(ctx->renderer, storageW, storageH);
        LOGI("nativeResize: frame=%dx%d storage=%dx%d", width, height, storageW, storageH);
    } else {
        LOGI("nativeResize: frame=%dx%d (no storage size)", width, height);
    }
    ctx->has_cached_frame = 0;
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeClearCache(JNIEnv *env, jobject thiz, jlong ctx_ptr) {
    (void)env;
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx) return;

    if (ctx->track) {
        ass_flush_events(ctx->track);
    }
    ctx->has_cached_frame = 0;
}

JNIEXPORT jint JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeConsumeErrorCount(JNIEnv *env, jobject thiz, jlong ctx_ptr) {
    (void)env;
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx) return 0;
    return (jint)atomic_exchange_explicit(&ctx->error_count, 0, memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_dev_jdtech_jellyfin_player_core_subtitles_LibassRenderer_nativeDestroy(JNIEnv *env, jobject thiz, jlong ctx_ptr) {
    (void)env;
    (void)thiz;
    LibassContext *ctx = (LibassContext *)(uintptr_t)ctx_ptr;
    if (!ctx) return;

    if (ctx->track) ass_free_track(ctx->track);
    if (ctx->renderer) ass_renderer_done(ctx->renderer);
    if (ctx->library) ass_library_done(ctx->library);
    free(ctx);
}
