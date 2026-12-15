#ifndef SPATIALFIN_ASS_RGBA_BLEND_H
#define SPATIALFIN_ASS_RGBA_BLEND_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    int w;
    int h;
    int stride;
    const uint8_t *bitmap;
    uint32_t color; // libass 0xRRGGBBAA where AA is inverted (0=opaque, 255=transparent)
    int dst_x;
    int dst_y;
} AssBlendImage;

typedef struct {
    int has_content;
    int dirty_x;
    int dirty_y;
    int dirty_w;
    int dirty_h;
} AssBlendBounds;

/**
 * Composites a single libass glyph bitmap into a premultiplied RGBA_8888 destination buffer.
 *
 * Android Bitmap.Config.ARGB_8888 (Skia kRGBA_8888_SkColorType) and ANativeWindow
 * WINDOW_FORMAT_RGBA_8888 both use little-endian memory bytes [R, G, B, A]:
 *   uint32_t = ((uint32_t)a << 24) | ((uint32_t)b << 16) | ((uint32_t)g << 8) | (uint32_t)r
 *
 * Destination pixels are unpacked and repacked in premultiplied [R, G, B, A], with
 * out_r, out_g, out_b clamped <= out_a to preserve Skia/Impress premultiplied invariants.
 */
static inline void ass_blend_image_rgba8888(
    const AssBlendImage *cur,
    uint8_t *dst_bytes,
    int dst_w,
    int dst_h,
    size_t stride_bytes,
    int *dirty_x1,
    int *dirty_y1,
    int *dirty_x2,
    int *dirty_y2,
    int *has_content
) {
    if (!cur || !cur->bitmap || cur->w <= 0 || cur->h <= 0 || !dst_bytes) {
        return;
    }

    int x0 = cur->dst_x < 0 ? 0 : cur->dst_x;
    int y0 = cur->dst_y < 0 ? 0 : cur->dst_y;
    int x1 = cur->dst_x + cur->w;
    int y1 = cur->dst_y + cur->h;
    if (x1 > dst_w) x1 = dst_w;
    if (y1 > dst_h) y1 = dst_h;
    if (x0 >= x1 || y0 >= y1) {
        return;
    }

    uint32_t r = (cur->color >> 24) & 0xFFu;
    uint32_t g = (cur->color >> 16) & 0xFFu;
    uint32_t b = (cur->color >> 8) & 0xFFu;
    uint32_t a = 255u - (cur->color & 0xFFu);
    if (a == 0u) {
        return;
    }

    *has_content = 1;
    if (x0 < *dirty_x1) *dirty_x1 = x0;
    if (y0 < *dirty_y1) *dirty_y1 = y0;
    if (x1 > *dirty_x2) *dirty_x2 = x1;
    if (y1 > *dirty_y2) *dirty_y2 = y1;

    for (int dst_y = y0; dst_y < y1; dst_y++) {
        int src_y = dst_y - cur->dst_y;
        const uint8_t *src_row = cur->bitmap + (size_t)src_y * (size_t)cur->stride;
        uint32_t *dst_row = (uint32_t *)(dst_bytes + (size_t)dst_y * stride_bytes);

        for (int dst_x = x0; dst_x < x1; dst_x++) {
            int src_x = dst_x - cur->dst_x;
            uint32_t glyph_alpha = src_row[src_x];
            uint32_t src_a = (glyph_alpha * a + 127u) / 255u;
            if (src_a == 0u) {
                continue;
            }

            uint32_t *dst = &dst_row[dst_x];
            uint32_t dst_pixel = *dst;

            // Unpack little-endian [R, G, B, A] premultiplied destination pixel.
            uint32_t dst_r = dst_pixel & 0xFFu;
            uint32_t dst_g = (dst_pixel >> 8) & 0xFFu;
            uint32_t dst_b = (dst_pixel >> 16) & 0xFFu;
            uint32_t dst_a = (dst_pixel >> 24) & 0xFFu;

            // Premultiplied Porter-Duff Src-Over:
            //   out_a = src_a + dst_a * (1 - src_a)
            //   out_c = (src_c * src_a) + dst_c_premul * (1 - src_a)
            uint32_t inv_src_a = 255u - src_a;
            uint32_t out_a = src_a + (dst_a * inv_src_a + 127u) / 255u;
            uint32_t out_r = (r * src_a + dst_r * inv_src_a + 127u) / 255u;
            uint32_t out_g = (g * src_a + dst_g * inv_src_a + 127u) / 255u;
            uint32_t out_b = (b * src_a + dst_b * inv_src_a + 127u) / 255u;

            if (out_a > 255u) out_a = 255u;
            if (out_r > out_a) out_r = out_a;
            if (out_g > out_a) out_g = out_a;
            if (out_b > out_a) out_b = out_a;

            // Pack little-endian [R, G, B, A].
            *dst = (out_a << 24) | (out_b << 16) | (out_g << 8) | out_r;
        }
    }
}

#endif // SPATIALFIN_ASS_RGBA_BLEND_H
