#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "../../main/cpp/ass_rgba_blend.h"

static void test_pure_red_and_pure_blue(void) {
    // 4x2 buffer with padded stride (24 bytes per row instead of 16 bytes)
    uint8_t buf[2 * 24];
    memset(buf, 0, sizeof(buf));

    uint8_t glyph[1] = {255};
    int dx1 = 4, dy1 = 2, dx2 = 0, dy2 = 0, has_content = 0;

    // Pure opaque red in libass format (0xRRGGBBAA, AA=0x00 is opaque)
    AssBlendImage red_img = {
        .w = 1, .h = 1, .stride = 1, .bitmap = glyph,
        .color = 0xFF000000u, .dst_x = 1, .dst_y = 0,
    };
    ass_blend_image_rgba8888(&red_img, buf, 4, 2, 24, &dx1, &dy1, &dx2, &dy2, &has_content);
    assert(has_content == 1);
    assert(buf[4 + 0] == 0xFF); // R
    assert(buf[4 + 1] == 0x00); // G
    assert(buf[4 + 2] == 0x00); // B
    assert(buf[4 + 3] == 0xFF); // A

    // Pure opaque blue in libass format (0x0000FF00)
    AssBlendImage blue_img = {
        .w = 1, .h = 1, .stride = 1, .bitmap = glyph,
        .color = 0x0000FF00u, .dst_x = 2, .dst_y = 1,
    };
    ass_blend_image_rgba8888(&blue_img, buf, 4, 2, 24, &dx1, &dy1, &dx2, &dy2, &has_content);
    // Row 1 starts at byte offset 24 (padded stride); x=2 is +8
    assert(buf[24 + 8 + 0] == 0x00); // R
    assert(buf[24 + 8 + 1] == 0x00); // G
    assert(buf[24 + 8 + 2] == 0xFF); // B
    assert(buf[24 + 8 + 3] == 0xFF); // A

    assert(dx1 == 1 && dy1 == 0 && dx2 == 3 && dy2 == 2);
}

static void test_multilayer_unpack_and_premul_clamp(void) {
    uint8_t buf[4];
    memset(buf, 0, sizeof(buf));
    uint8_t glyph_full[1] = {255};
    uint8_t glyph_half[1] = {128};
    int dx1 = 1, dy1 = 1, dx2 = 0, dy2 = 0, has_content = 0;

    // Layer 1: opaque pure red underneath
    AssBlendImage base_red = {
        .w = 1, .h = 1, .stride = 1, .bitmap = glyph_full,
        .color = 0xFF000000u, .dst_x = 0, .dst_y = 0,
    };
    ass_blend_image_rgba8888(&base_red, buf, 1, 1, 4, &dx1, &dy1, &dx2, &dy2, &has_content);
    assert(buf[0] == 0xFF && buf[1] == 0x00 && buf[2] == 0x00 && buf[3] == 0xFF);

    // Layer 2: ~50% alpha pure blue over red -> should yield ~50% R, 0% G, ~50% B, 100% A
    AssBlendImage over_blue = {
        .w = 1, .h = 1, .stride = 1, .bitmap = glyph_half,
        .color = 0x0000FF00u, .dst_x = 0, .dst_y = 0,
    };
    ass_blend_image_rgba8888(&over_blue, buf, 1, 1, 4, &dx1, &dy1, &dx2, &dy2, &has_content);
    assert(buf[0] >= 126 && buf[0] <= 128); // R preserved via [R,G,B,A] unpack
    assert(buf[1] == 0);                    // G stays 0
    assert(buf[2] >= 127 && buf[2] <= 129); // B blended
    assert(buf[3] == 255);                  // A stays opaque

    // Premultiplied invariant check across semi-transparent white layers
    memset(buf, 0, sizeof(buf));
    AssBlendImage semi_white = {
        .w = 1, .h = 1, .stride = 1, .bitmap = glyph_half,
        .color = 0xFFFFFF80u, .dst_x = 0, .dst_y = 0,
    };
    for (int i = 0; i < 4; i++) {
        ass_blend_image_rgba8888(&semi_white, buf, 1, 1, 4, &dx1, &dy1, &dx2, &dy2, &has_content);
        assert(buf[0] <= buf[3]);
        assert(buf[1] <= buf[3]);
        assert(buf[2] <= buf[3]);
    }
}

int main(void) {
    test_pure_red_and_pure_blue();
    test_multilayer_unpack_and_premul_clamp();
    printf("ass_rgba_blend_test: PASS\n");
    return 0;
}
