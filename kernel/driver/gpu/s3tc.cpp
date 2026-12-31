#include "s3tc.hpp"

#include <algorithm>
#include <cstring>

namespace s3tc {
namespace {

// The colours of BC1, 2 and 3. Only BC1 has the mode with three colours and nothing.
void colours(const uint8_t* b, bool bc1, uint8_t* out) {
    const uint32_t c[2] = {uint32_t(b[0] | b[1] << 8), uint32_t(b[2] | b[3] << 8)};
    uint8_t p[4][4];
    for (int i = 0; i < 2; ++i) {
        const uint32_t r = c[i] >> 11, g = c[i] >> 5 & 63, l = c[i] & 31;
        p[i][0] = uint8_t(r << 3 | r >> 2), p[i][1] = uint8_t(g << 2 | g >> 4), p[i][2] = uint8_t(l << 3 | l >> 2), p[i][3] = 255;
    }
    const bool four = !bc1 || c[0] > c[1];
    for (int k = 0; k < 3; ++k) {
        p[2][k] = uint8_t(four ? (2 * p[0][k] + p[1][k] + 1) / 3 : (p[0][k] + p[1][k] + 1) / 2);
        p[3][k] = uint8_t(four ? (p[0][k] + 2 * p[1][k] + 1) / 3 : 0);
    }
    p[2][3] = 255, p[3][3] = four ? 255 : 0;
    for (int i = 0; i < 16; ++i) std::memcpy(out + i * 4, p[b[4 + i / 4] >> (i % 4 * 2) & 3], 4);
}

// One channel: BC4, each half of BC5, and the alpha of BC3. Writes every `step` bytes.
void channel(const uint8_t* b, bool is_signed, uint8_t* out, int step) {
    int v[8];
    for (int i = 0; i < 2; ++i) v[i] = is_signed ? std::max(-127, int(int8_t(b[i]))) : b[i];
    const int n = v[0] > v[1] ? 7 : 5;
    for (int i = 1; i < n; ++i) {
        const int sum = (n - i) * v[0] + i * v[1];
        v[i + 1] = (sum + (sum < 0 ? -n / 2 : n / 2)) / n;
    }
    if (n == 5) v[6] = is_signed ? -127 : 0, v[7] = is_signed ? 127 : 255;
    uint64_t bits = 0;
    for (int i = 0; i < 6; ++i) bits |= uint64_t(b[2 + i]) << (8 * i);
    for (int i = 0; i < 16; ++i) out[i * step] = uint8_t(v[bits >> (3 * i) & 7]);
}

}  // namespace

void decode(int kind, bool is_signed, const uint8_t* b, uint8_t* out) {
    switch (kind) {
    case 1: colours(b, true, out); break;
    case 2:
        colours(b + 8, false, out);
        for (int i = 0; i < 16; ++i) out[i * 4 + 3] = uint8_t((b[i / 2] >> (i % 2 * 4) & 15) * 17);
        break;
    case 3:
        colours(b + 8, false, out);
        channel(b, false, out + 3, 4);
        break;
    case 4: channel(b, is_signed, out, 1); break;
    case 5:
        channel(b, is_signed, out, 2);
        channel(b + 8, is_signed, out + 1, 2);
        break;
    }
}

}  // namespace s3tc
