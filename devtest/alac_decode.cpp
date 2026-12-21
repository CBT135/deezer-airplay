// Decodes length-prefixed ALAC frames with Apple's reference decoder and writes raw s16le stereo PCM.
#include <cstdio>
#include <cstdint>
#include <vector>
#include "ALACDecoder.h"
#include "ALACBitUtilities.h"

int main(int argc, char** argv) {
    uint8_t cookie[24] = {0,0,1,0x60, 0, 16, 40, 10, 14, 2, 0,255, 0,0,0,0, 0,0,0,0, 0,0,0xAC,0x44};
    ALACDecoder dec;
    if (dec.Init(cookie, sizeof cookie) != 0) { fprintf(stderr, "init failed\n"); return 1; }
    FILE* in = fopen(argv[1], "rb"); FILE* out = fopen(argv[2], "wb");
    uint8_t lenb[4]; int frames = 0, errs = 0;
    while (fread(lenb, 1, 4, in) == 4) {
        uint32_t len = (lenb[0]<<24)|(lenb[1]<<16)|(lenb[2]<<8)|lenb[3];
        std::vector<uint8_t> buf(len + 8, 0);
        fread(buf.data(), 1, len, in);
        BitBuffer bb; BitBufferInit(&bb, buf.data(), len);
        int16_t pcm[352 * 2]; uint32_t got = 0;
        int st = dec.Decode(&bb, (uint8_t*)pcm, 352, 2, &got);
        if (st != 0 || got != 352) errs++;
        if (got <= 352) fwrite(pcm, 2, got * 2, out); frames++;
    }
    printf("decoded %d packets, %d errors\n", frames, errs);
    return 0;
}
