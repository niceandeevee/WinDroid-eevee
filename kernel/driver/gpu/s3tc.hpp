// BC1 to BC5 blocks to texels, for GPUs without them (many of Android's have only ETC2 and ASTC). After the Khronos Data
// Format Specification, "S3TC" and "RGTC compressed texture image formats".
#pragma once
#include <cstdint>

namespace s3tc {
constexpr uint32_t texel_bytes(int kind) { return kind <= 3 ? 4 : kind == 4 ? 1 : 2; }
// kind: 1 to 5, as in the format's name. Writes 16 texels of texel_bytes(kind), row by row.
void decode(int kind, bool is_signed, const uint8_t* block, uint8_t* out);
}
