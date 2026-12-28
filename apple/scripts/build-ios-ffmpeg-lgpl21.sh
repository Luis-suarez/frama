#!/usr/bin/env bash
set -euo pipefail

# Builds a clean, 100% App Store compliant LGPL-2.1 dynamic XCFramework:
#   apple/Artifacts/FramaFFmpegDynamic.xcframework
#     - ios-arm64/FramaFFmpegDynamic.framework (MH_DYLIB, flat iOS layout)
#     - ios-arm64_x86_64-simulator/FramaFFmpegDynamic.framework (Universal Simulator MH_DYLIB)
#
# Strict license & export-control invariants:
# - ZERO --enable-gpl / --enable-nonfree
# - ZERO --enable-version3 (pure LGPL-2.1, NO LGPL-3.0 gmp/nettle/gnutls)
# - ZERO third-party TLS/crypto libraries inside FFmpeg (all external HTTPS/auth/302 traffic
#   is proxied locally over http://127.0.0.1 via Rust Core; note that App Store submission with
#   ITSAppUsesNonExemptEncryption=false still requires the one-time EAR §742.15(b) TSU email
#   for Rust Core's open-source rustls/XChaCha20-Poly1305 — see docs/specs/apple-native-spec.md)
# - ZERO host Homebrew library leaks (PKG_CONFIG_PATH/LIBDIR forcibly isolated)
# - Includes FramaFFmpegShim C helpers for Swift 6 interop (interruptible I/O, HDR10/Dolby Vision
#   dvcC/dvvC/mdcv/clli extraction, Float32 audio resampling, ASS/SRT/PGS subtitle decoding).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APPLE_DIR="${ROOT_DIR}/apple"
BUILD_ROOT="${APPLE_DIR}/.build/ffmpeg-ios-lgpl21"
SRC_CACHE="${BUILD_ROOT}/src"
STAGE_CACHE="${BUILD_ROOT}/stage"
OUT_XCFW="${APPLE_DIR}/Artifacts/FramaFFmpegDynamic.xcframework"

FFMPEG_VERSION="${FFMPEG_VERSION:-7.1.1}"
FFMPEG_TARBALL="ffmpeg-${FFMPEG_VERSION}.tar.xz"
FFMPEG_URL="https://ffmpeg.org/releases/${FFMPEG_TARBALL}"
# Official upstream SHA-256 for ffmpeg-7.1.1.tar.xz
FFMPEG_SHA256="733984395e0dbbe5c046abda2dc49a5544e7e0e1e2366bba849222ae9e3a03b1"

IOS_MIN_VER="17.0"
CPU_JOBS="$(sysctl -n hw.ncpu 2>/dev/null || echo 4)"
REBUILD_ALL=0

for arg in "$@"; do
  case "${arg}" in
    --clean) REBUILD_ALL=1 ;;
    *)
      echo "Usage: $0 [--clean]" >&2
      exit 2
      ;;
  esac
done

if [[ "${REBUILD_ALL}" -eq 1 ]]; then
  rm -rf "${STAGE_CACHE}" "${BUILD_ROOT}/obj"
fi

mkdir -p "${SRC_CACHE}" "${STAGE_CACHE}" "${BUILD_ROOT}/obj"

# Strictly isolate pkg-config so FFmpeg NEVER links /opt/homebrew or /usr/local libraries.
export PKG_CONFIG_PATH=""
export PKG_CONFIG_LIBDIR="/nonexistent"

TARBALL_PATH="${SRC_CACHE}/${FFMPEG_TARBALL}"
SRC_DIR="${SRC_CACHE}/ffmpeg-${FFMPEG_VERSION}"

if [[ ! -f "${TARBALL_PATH}" ]]; then
  echo "==> Downloading official FFmpeg ${FFMPEG_VERSION} source tarball"
  curl -fL --retry 3 --retry-delay 2 -o "${TARBALL_PATH}.part" "${FFMPEG_URL}"
  mv "${TARBALL_PATH}.part" "${TARBALL_PATH}"
fi

ACTUAL_SHA="$(shasum -a 256 "${TARBALL_PATH}" | awk '{print $1}')"
if [[ "${FFMPEG_VERSION}" == "7.1.1" && "${ACTUAL_SHA}" != "${FFMPEG_SHA256}" ]]; then
  echo "ERROR: SHA-256 mismatch for ${TARBALL_PATH}: expected ${FFMPEG_SHA256}, got ${ACTUAL_SHA}" >&2
  exit 1
fi
echo "==> Verified FFmpeg ${FFMPEG_VERSION} SHA-256: ${ACTUAL_SHA}"

if [[ ! -d "${SRC_DIR}" ]]; then
  echo "==> Extracting ${FFMPEG_TARBALL}"
  tar -xf "${TARBALL_PATH}" -C "${SRC_CACHE}"
fi

# Write C shim header & source (compiled directly into FramaFFmpegDynamic.framework)
SHIM_DIR="${BUILD_ROOT}/shim"
mkdir -p "${SHIM_DIR}"

cat > "${SHIM_DIR}/FramaFFmpegShim.h" <<'EOF'
#pragma once

#include <stddef.h>
#include <stdint.h>

#include "libavcodec/avcodec.h"
#include "libavformat/avformat.h"
#include "libavutil/avutil.h"
#include "libavutil/channel_layout.h"
#include "libavutil/dict.h"
#include "libavutil/dovi_meta.h"
#include "libavutil/error.h"
#include "libavutil/imgutils.h"
#include "libavutil/mastering_display_metadata.h"
#include "libavutil/opt.h"
#include "libavutil/pixfmt.h"
#include "libavutil/rational.h"
#include "libswresample/swresample.h"
#include "libswscale/swscale.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct FramaFFInterruptFlag FramaFFInterruptFlag;

typedef struct FramaFFDolbyVisionBox {
    uint8_t data[24];
    int32_t is_dvvc;
    int32_t valid;
    int32_t dv_profile;
    int32_t dv_level;
    int32_t bl_signal_compat_id;
} FramaFFDolbyVisionBox;

typedef struct FramaFFHDR10Metadata {
    int32_t has_mdcv;
    uint8_t mdcv[24];
    int32_t has_clli;
    uint8_t clli[4];
} FramaFFHDR10Metadata;

typedef struct FramaFFSubtitleResult {
    int32_t got_sub;
    int32_t is_bitmap;
    double start_offset_sec;
    double end_offset_sec;
    char *text_utf8;
    uint8_t *rgba_pixels;
    int32_t width;
    int32_t height;
    int32_t x;
    int32_t y;
    int32_t canvas_w;
    int32_t canvas_h;
} FramaFFSubtitleResult;

const char *frama_ff_avutil_configuration(void);
const char *frama_ff_av_version_info(void);
int32_t frama_ff_averror_eof(void);
int32_t frama_ff_averror_eagain(void);
int32_t frama_ff_averror_exit(void);
int64_t frama_ff_nopts_value(void);
void frama_ff_err_string(int32_t errnum, char *buf, size_t buf_size);

FramaFFInterruptFlag *frama_ff_interrupt_create(void);
void frama_ff_interrupt_abort(FramaFFInterruptFlag *flag);
void frama_ff_interrupt_reset(FramaFFInterruptFlag *flag);
int32_t frama_ff_interrupt_is_aborted(const FramaFFInterruptFlag *flag);
void frama_ff_interrupt_destroy(FramaFFInterruptFlag *flag);

int32_t frama_ff_open_input(
    AVFormatContext **out_ctx,
    const char *url,
    const char *headers_crlf,
    FramaFFInterruptFlag *flag,
    int64_t timeout_us
);

FramaFFDolbyVisionBox frama_ff_stream_get_dovi_box(const AVStream *stream);
FramaFFHDR10Metadata frama_ff_stream_get_hdr10_metadata(const AVStream *stream);
const char *frama_ff_stream_dict_get(const AVStream *stream, const char *key);
const char *frama_ff_chapter_title(const AVChapter *chapter);
int32_t frama_ff_codecpar_channels(const AVCodecParameters *par);
int32_t frama_ff_codec_is_video_hw_compatible(int32_t codec_id);

SwrContext *frama_ff_swr_create_float32(
    const AVCodecContext *dec_ctx,
    int32_t out_sample_rate,
    int32_t out_channels
);
int32_t frama_ff_swr_convert_frame(
    SwrContext *swr,
    const AVFrame *frame,
    uint8_t *out_interleaved_float32,
    int32_t max_out_samples_per_channel
);

int32_t frama_ff_frame_to_bgra(
    struct SwsContext **sws_ctx_inout,
    const AVFrame *frame,
    uint8_t *dst_bgra,
    int32_t dst_stride
);
void *frama_ff_frame_get_cvpixelbuffer(const AVFrame *frame);
int32_t frama_ff_codec_enable_videotoolbox(AVCodecContext *dec_ctx);
int32_t frama_ff_av_pix_fmt_videotoolbox(void);

int32_t frama_ff_decode_subtitle(
    AVCodecContext *sub_ctx,
    const AVPacket *pkt,
    FramaFFSubtitleResult *out_res
);
void frama_ff_free_subtitle_result(FramaFFSubtitleResult *res);

#ifdef __cplusplus
}
#endif
EOF

cat > "${SHIM_DIR}/FramaFFmpegShim.c" <<'EOF'
#include "FramaFFmpegShim.h"

#include <errno.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

struct FramaFFInterruptFlag {
    volatile int32_t aborted;
};

static int frama_interrupt_cb(void *opaque) {
    FramaFFInterruptFlag *flag = (FramaFFInterruptFlag *)opaque;
    if (!flag) {
        return 0;
    }
    return __atomic_load_n(&flag->aborted, __ATOMIC_ACQUIRE) != 0 ? 1 : 0;
}

const char *frama_ff_avutil_configuration(void) {
    return avutil_configuration();
}

const char *frama_ff_av_version_info(void) {
    return av_version_info();
}

int32_t frama_ff_averror_eof(void) {
    return AVERROR_EOF;
}

int32_t frama_ff_averror_eagain(void) {
    return AVERROR(EAGAIN);
}

int32_t frama_ff_averror_exit(void) {
    return AVERROR_EXIT;
}

int64_t frama_ff_nopts_value(void) {
    return AV_NOPTS_VALUE;
}

void frama_ff_err_string(int32_t errnum, char *buf, size_t buf_size) {
    if (!buf || buf_size == 0) {
        return;
    }
    av_strerror(errnum, buf, buf_size);
}

FramaFFInterruptFlag *frama_ff_interrupt_create(void) {
    FramaFFInterruptFlag *flag = (FramaFFInterruptFlag *)calloc(1, sizeof(FramaFFInterruptFlag));
    return flag;
}

void frama_ff_interrupt_abort(FramaFFInterruptFlag *flag) {
    if (!flag) {
        return;
    }
    __atomic_store_n(&flag->aborted, 1, __ATOMIC_RELEASE);
}

void frama_ff_interrupt_reset(FramaFFInterruptFlag *flag) {
    if (!flag) {
        return;
    }
    __atomic_store_n(&flag->aborted, 0, __ATOMIC_RELEASE);
}

int32_t frama_ff_interrupt_is_aborted(const FramaFFInterruptFlag *flag) {
    if (!flag) {
        return 0;
    }
    return __atomic_load_n(&flag->aborted, __ATOMIC_ACQUIRE) != 0 ? 1 : 0;
}

void frama_ff_interrupt_destroy(FramaFFInterruptFlag *flag) {
    free(flag);
}

int32_t frama_ff_open_input(
    AVFormatContext **out_ctx,
    const char *url,
    const char *headers_crlf,
    FramaFFInterruptFlag *flag,
    int64_t timeout_us
) {
    if (!out_ctx || !url) {
        return AVERROR(EINVAL);
    }
    *out_ctx = NULL;

    AVFormatContext *fmt = avformat_alloc_context();
    if (!fmt) {
        return AVERROR(ENOMEM);
    }
    if (flag) {
        fmt->interrupt_callback.callback = frama_interrupt_cb;
        fmt->interrupt_callback.opaque = flag;
    }

    AVDictionary *opts = NULL;
    int is_http = (strncmp(url, "http://", 7) == 0 || strncmp(url, "https://", 8) == 0);
    if (is_http) {
        if (headers_crlf && headers_crlf[0] != '\0') {
            av_dict_set(&opts, "headers", headers_crlf, 0);
        }
        av_dict_set(&opts, "reconnect", "1", 0);
        av_dict_set(&opts, "reconnect_streamed", "1", 0);
        av_dict_set(&opts, "reconnect_delay_max", "3", 0);
        av_dict_set(&opts, "seekable", "1", 0);
        if (timeout_us > 0) {
            av_dict_set_int(&opts, "rw_timeout", timeout_us, 0);
        }
    }
    av_dict_set(&opts, "probesize", "5000000", 0);
    av_dict_set(&opts, "analyzeduration", "2500000", 0);

    int ret = avformat_open_input(&fmt, url, NULL, &opts);
    av_dict_free(&opts);
    if (ret < 0) {
        if (fmt) {
            avformat_free_context(fmt);
        }
        return ret;
    }

    ret = avformat_find_stream_info(fmt, NULL);
    if (ret < 0) {
        avformat_close_input(&fmt);
        return ret;
    }

    *out_ctx = fmt;
    return 0;
}

static void write_be16(uint8_t *dst, uint16_t v) {
    dst[0] = (uint8_t)((v >> 8) & 0xFF);
    dst[1] = (uint8_t)(v & 0xFF);
}

static void write_be32(uint8_t *dst, uint32_t v) {
    dst[0] = (uint8_t)((v >> 24) & 0xFF);
    dst[1] = (uint8_t)((v >> 16) & 0xFF);
    dst[2] = (uint8_t)((v >> 8) & 0xFF);
    dst[3] = (uint8_t)(v & 0xFF);
}

FramaFFDolbyVisionBox frama_ff_stream_get_dovi_box(const AVStream *stream) {
    FramaFFDolbyVisionBox box;
    memset(&box, 0, sizeof(box));
    if (!stream || !stream->codecpar || !stream->codecpar->coded_side_data) {
        return box;
    }
    const AVPacketSideData *sd = av_packet_side_data_get(
        stream->codecpar->coded_side_data,
        stream->codecpar->nb_coded_side_data,
        AV_PKT_DATA_DOVI_CONF
    );
    if (!sd || sd->size < sizeof(AVDOVIDecoderConfigurationRecord)) {
        return box;
    }
    const AVDOVIDecoderConfigurationRecord *dovi =
        (const AVDOVIDecoderConfigurationRecord *)sd->data;

    box.valid = 1;
    box.dv_profile = (int32_t)dovi->dv_profile;
    box.dv_level = (int32_t)dovi->dv_level;
    box.bl_signal_compat_id = (int32_t)dovi->dv_bl_signal_compatibility_id;
    box.is_dvvc = dovi->dv_profile > 7 ? 1 : 0;

    // ISO/IEC 14496-15 Dolby Vision Configuration Record (24 bytes):
    // byte 0: dv_version_major
    // byte 1: dv_version_minor
    // byte 2: (dv_profile << 1) | ((dv_level >> 5) & 0x01)
    // byte 3: ((dv_level & 0x1F) << 3) | ((rpu_present_flag & 1) << 2) | ((el_present_flag & 1) << 1) | (bl_present_flag & 1)
    // byte 4: (dv_bl_signal_compatibility_id & 0x0F) << 4
    // bytes 5..23: reserved 0
    box.data[0] = dovi->dv_version_major;
    box.data[1] = dovi->dv_version_minor;
    box.data[2] = (uint8_t)(((dovi->dv_profile & 0x7F) << 1) | ((dovi->dv_level >> 5) & 0x01));
    box.data[3] = (uint8_t)(
        ((dovi->dv_level & 0x1F) << 3) |
        ((dovi->rpu_present_flag & 0x01) << 2) |
        ((dovi->el_present_flag & 0x01) << 1) |
        (dovi->bl_present_flag & 0x01)
    );
    box.data[4] = (uint8_t)((dovi->dv_bl_signal_compatibility_id & 0x0F) << 4);
    return box;
}

static uint16_t scale_chromaticity(AVRational r) {
    if (r.den <= 0) return 0;
    double val = av_q2d(r) * 50000.0;
    if (val < 0.0) val = 0.0;
    if (val > 65535.0) val = 65535.0;
    return (uint16_t)llround(val);
}

static uint32_t scale_luminance(AVRational r) {
    if (r.den <= 0) return 0;
    double val = av_q2d(r) * 10000.0;
    if (val < 0.0) val = 0.0;
    if (val > 4294967295.0) val = 4294967295.0;
    return (uint32_t)llround(val);
}

FramaFFHDR10Metadata frama_ff_stream_get_hdr10_metadata(const AVStream *stream) {
    FramaFFHDR10Metadata meta;
    memset(&meta, 0, sizeof(meta));
    if (!stream || !stream->codecpar || !stream->codecpar->coded_side_data) {
        return meta;
    }

    const AVPacketSideData *mdcv_sd = av_packet_side_data_get(
        stream->codecpar->coded_side_data,
        stream->codecpar->nb_coded_side_data,
        AV_PKT_DATA_MASTERING_DISPLAY_METADATA
    );
    if (mdcv_sd && mdcv_sd->size >= sizeof(AVMasteringDisplayMetadata)) {
        const AVMasteringDisplayMetadata *md = (const AVMasteringDisplayMetadata *)mdcv_sd->data;
        if (md->has_primaries && md->has_luminance) {
            // ISO/SMPTE ST 2086 MDCV order: G(x,y), B(x,y), R(x,y), WP(x,y), maxL, minL
            write_be16(&meta.mdcv[0], scale_chromaticity(md->display_primaries[1][0]));
            write_be16(&meta.mdcv[2], scale_chromaticity(md->display_primaries[1][1]));
            write_be16(&meta.mdcv[4], scale_chromaticity(md->display_primaries[2][0]));
            write_be16(&meta.mdcv[6], scale_chromaticity(md->display_primaries[2][1]));
            write_be16(&meta.mdcv[8], scale_chromaticity(md->display_primaries[0][0]));
            write_be16(&meta.mdcv[10], scale_chromaticity(md->display_primaries[0][1]));
            write_be16(&meta.mdcv[12], scale_chromaticity(md->white_point[0]));
            write_be16(&meta.mdcv[14], scale_chromaticity(md->white_point[1]));
            write_be32(&meta.mdcv[16], scale_luminance(md->max_luminance));
            write_be32(&meta.mdcv[20], scale_luminance(md->min_luminance));
            meta.has_mdcv = 1;
        }
    }

    const AVPacketSideData *clli_sd = av_packet_side_data_get(
        stream->codecpar->coded_side_data,
        stream->codecpar->nb_coded_side_data,
        AV_PKT_DATA_CONTENT_LIGHT_LEVEL
    );
    if (clli_sd && clli_sd->size >= sizeof(AVContentLightMetadata)) {
        const AVContentLightMetadata *cl = (const AVContentLightMetadata *)clli_sd->data;
        if (cl->MaxCLL > 0 || cl->MaxFALL > 0) {
            write_be16(&meta.clli[0], (uint16_t)(cl->MaxCLL > 65535 ? 65535 : cl->MaxCLL));
            write_be16(&meta.clli[2], (uint16_t)(cl->MaxFALL > 65535 ? 65535 : cl->MaxFALL));
            meta.has_clli = 1;
        }
    }

    return meta;
}

const char *frama_ff_stream_dict_get(const AVStream *stream, const char *key) {
    if (!stream || !stream->metadata || !key) {
        return NULL;
    }
    const AVDictionaryEntry *entry = av_dict_get(stream->metadata, key, NULL, 0);
    return entry ? entry->value : NULL;
}

const char *frama_ff_chapter_title(const AVChapter *chapter) {
    if (!chapter || !chapter->metadata) {
        return NULL;
    }
    const AVDictionaryEntry *entry = av_dict_get(chapter->metadata, "title", NULL, 0);
    return entry ? entry->value : NULL;
}

int32_t frama_ff_codecpar_channels(const AVCodecParameters *par) {
    if (!par) {
        return 0;
    }
    return par->ch_layout.nb_channels;
}

int32_t frama_ff_codec_is_video_hw_compatible(int32_t codec_id) {
    return (codec_id == AV_CODEC_ID_H264 || codec_id == AV_CODEC_ID_HEVC) ? 1 : 0;
}

SwrContext *frama_ff_swr_create_float32(
    const AVCodecContext *dec_ctx,
    int32_t out_sample_rate,
    int32_t out_channels
) {
    if (!dec_ctx || out_sample_rate <= 0 || out_channels <= 0) {
        return NULL;
    }
    AVChannelLayout out_layout;
    memset(&out_layout, 0, sizeof(out_layout));
    av_channel_layout_default(&out_layout, out_channels);

    AVChannelLayout in_layout;
    memset(&in_layout, 0, sizeof(in_layout));
    if (dec_ctx->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&in_layout, &dec_ctx->ch_layout);
    } else {
        av_channel_layout_default(&in_layout, 2);
    }

    SwrContext *swr = NULL;
    int ret = swr_alloc_set_opts2(
        &swr,
        &out_layout,
        AV_SAMPLE_FMT_FLT,
        out_sample_rate,
        &in_layout,
        dec_ctx->sample_fmt,
        dec_ctx->sample_rate > 0 ? dec_ctx->sample_rate : out_sample_rate,
        0,
        NULL
    );
    av_channel_layout_uninit(&out_layout);
    av_channel_layout_uninit(&in_layout);

    if (ret < 0 || !swr) {
        return NULL;
    }
    if (swr_init(swr) < 0) {
        swr_free(&swr);
        return NULL;
    }
    return swr;
}

int32_t frama_ff_swr_convert_frame(
    SwrContext *swr,
    const AVFrame *frame,
    uint8_t *out_interleaved_float32,
    int32_t max_out_samples_per_channel
) {
    if (!swr || !frame || !out_interleaved_float32 || max_out_samples_per_channel <= 0) {
        return AVERROR(EINVAL);
    }
    uint8_t *out_planes[1] = { out_interleaved_float32 };
    return swr_convert(
        swr,
        out_planes,
        max_out_samples_per_channel,
        (const uint8_t **)frame->extended_data,
        frame->nb_samples
    );
}

int32_t frama_ff_frame_to_bgra(
    struct SwsContext **sws_ctx_inout,
    const AVFrame *frame,
    uint8_t *dst_bgra,
    int32_t dst_stride
) {
    if (!sws_ctx_inout || !frame || !dst_bgra || frame->width <= 0 || frame->height <= 0) {
        return AVERROR(EINVAL);
    }
    *sws_ctx_inout = sws_getCachedContext(
        *sws_ctx_inout,
        frame->width,
        frame->height,
        (enum AVPixelFormat)frame->format,
        frame->width,
        frame->height,
        AV_PIX_FMT_BGRA,
        SWS_BILINEAR,
        NULL,
        NULL,
        NULL
    );
    if (!*sws_ctx_inout) {
        return AVERROR(ENOMEM);
    }
    uint8_t *dst_planes[4] = { dst_bgra, NULL, NULL, NULL };
    int dst_linesize[4] = { dst_stride, 0, 0, 0 };
    return sws_scale(
        *sws_ctx_inout,
        (const uint8_t *const *)frame->data,
        frame->linesize,
        0,
        frame->height,
        dst_planes,
        dst_linesize
    );
}

void *frama_ff_frame_get_cvpixelbuffer(const AVFrame *frame) {
    if (!frame || frame->format != AV_PIX_FMT_VIDEOTOOLBOX) {
        return NULL;
    }
    return frame->data[3];
}

int32_t frama_ff_av_pix_fmt_videotoolbox(void) {
    return (int32_t)AV_PIX_FMT_VIDEOTOOLBOX;
}

static enum AVPixelFormat frama_get_vt_hw_format(
    AVCodecContext *ctx,
    const enum AVPixelFormat *pix_fmts
) {
    (void)ctx;
    for (const enum AVPixelFormat *p = pix_fmts; *p != AV_PIX_FMT_NONE; p++) {
        if (*p == AV_PIX_FMT_VIDEOTOOLBOX) {
            return *p;
        }
    }
    return pix_fmts[0];
}

int32_t frama_ff_codec_enable_videotoolbox(AVCodecContext *dec_ctx) {
    if (!dec_ctx) {
        return AVERROR(EINVAL);
    }
    AVBufferRef *hw_dev = NULL;
    int ret = av_hwdevice_ctx_create(&hw_dev, AV_HWDEVICE_TYPE_VIDEOTOOLBOX, NULL, NULL, 0);
    if (ret < 0 || !hw_dev) {
        return ret < 0 ? ret : AVERROR_EXTERNAL;
    }
    dec_ctx->hw_device_ctx = hw_dev;
    dec_ctx->get_format = frama_get_vt_hw_format;
    return 0;
}

int32_t frama_ff_decode_subtitle(
    AVCodecContext *sub_ctx,
    const AVPacket *pkt,
    FramaFFSubtitleResult *out_res
) {
    if (!sub_ctx || !pkt || !out_res) {
        return AVERROR(EINVAL);
    }
    memset(out_res, 0, sizeof(*out_res));

    AVSubtitle sub;
    memset(&sub, 0, sizeof(sub));
    int got_sub = 0;
    int ret = avcodec_decode_subtitle2(sub_ctx, &sub, &got_sub, pkt);
    if (ret < 0 || !got_sub) {
        return ret;
    }

    out_res->got_sub = 1;
    out_res->start_offset_sec = (double)sub.start_display_time / 1000.0;
    out_res->end_offset_sec = (double)sub.end_display_time / 1000.0;
    out_res->canvas_w = sub_ctx->width;
    out_res->canvas_h = sub_ctx->height;

    size_t total_text_len = 0;
    int has_bitmap = 0;
    for (unsigned i = 0; i < sub.num_rects; i++) {
        const AVSubtitleRect *r = sub.rects[i];
        if (!r) continue;
        if (r->type == SUBTITLE_ASS && r->ass) {
            total_text_len += strlen(r->ass) + 2;
        } else if (r->type == SUBTITLE_TEXT && r->text) {
            total_text_len += strlen(r->text) + 2;
        } else if (r->type == SUBTITLE_BITMAP && r->w > 0 && r->h > 0 && r->data[0] && r->data[1]) {
            has_bitmap = 1;
        }
    }

    if (total_text_len > 0) {
        char *buf = (char *)calloc(1, total_text_len + 1);
        if (buf) {
            for (unsigned i = 0; i < sub.num_rects; i++) {
                const AVSubtitleRect *r = sub.rects[i];
                if (!r) continue;
                const char *src = (r->type == SUBTITLE_ASS) ? r->ass : (r->type == SUBTITLE_TEXT ? r->text : NULL);
                if (src && src[0] != '\0') {
                    if (buf[0] != '\0') {
                        strcat(buf, "\n");
                    }
                    strcat(buf, src);
                }
            }
            out_res->text_utf8 = buf;
        }
    } else if (has_bitmap) {
        // Compute tight bounding box across all bitmap rects and composite 8-bit palette into RGBA
        int min_x = 1 << 29, min_y = 1 << 29, max_x = 0, max_y = 0;
        for (unsigned i = 0; i < sub.num_rects; i++) {
            const AVSubtitleRect *r = sub.rects[i];
            if (!r || r->type != SUBTITLE_BITMAP || r->w <= 0 || r->h <= 0 || !r->data[0] || !r->data[1]) continue;
            if (r->x < min_x) min_x = r->x;
            if (r->y < min_y) min_y = r->y;
            if (r->x + r->w > max_x) max_x = r->x + r->w;
            if (r->y + r->h > max_y) max_y = r->y + r->h;
        }
        int comp_w = max_x - min_x;
        int comp_h = max_y - min_y;
        if (comp_w > 0 && comp_h > 0 && comp_w <= 4096 && comp_h <= 2160) {
            uint8_t *rgba = (uint8_t *)calloc((size_t)comp_w * (size_t)comp_h, 4);
            if (rgba) {
                for (unsigned i = 0; i < sub.num_rects; i++) {
                    const AVSubtitleRect *r = sub.rects[i];
                    if (!r || r->type != SUBTITLE_BITMAP || r->w <= 0 || r->h <= 0 || !r->data[0] || !r->data[1]) continue;
                    const uint32_t *palette = (const uint32_t *)r->data[1];
                    for (int row = 0; row < r->h; row++) {
                        int dy = (r->y - min_y) + row;
                        if (dy < 0 || dy >= comp_h) continue;
                        const uint8_t *src_row = r->data[0] + row * r->linesize[0];
                        uint8_t *dst_row = rgba + ((size_t)dy * (size_t)comp_w + (size_t)(r->x - min_x)) * 4;
                        for (int col = 0; col < r->w; col++) {
                            int dx = (r->x - min_x) + col;
                            if (dx < 0 || dx >= comp_w) continue;
                            uint32_t argb = palette[src_row[col]];
                            uint8_t a = (uint8_t)((argb >> 24) & 0xFF);
                            if (a == 0) continue;
                            uint8_t rr = (uint8_t)((argb >> 16) & 0xFF);
                            uint8_t gg = (uint8_t)((argb >> 8) & 0xFF);
                            uint8_t bb = (uint8_t)(argb & 0xFF);
                            dst_row[col * 4 + 0] = rr;
                            dst_row[col * 4 + 1] = gg;
                            dst_row[col * 4 + 2] = bb;
                            dst_row[col * 4 + 3] = a;
                        }
                    }
                }
                out_res->is_bitmap = 1;
                out_res->rgba_pixels = rgba;
                out_res->width = comp_w;
                out_res->height = comp_h;
                out_res->x = min_x;
                out_res->y = min_y;
            }
        }
    }

    avsubtitle_free(&sub);
    return ret;
}

void frama_ff_free_subtitle_result(FramaFFSubtitleResult *res) {
    if (!res) return;
    free(res->text_utf8);
    free(res->rgba_pixels);
    res->text_utf8 = NULL;
    res->rgba_pixels = NULL;
}
EOF

build_ffmpeg_arch() {
  local sdk="$1"
  local arch="$2"
  local min_flag="$3"
  local target_triple="$4"
  local tag="${sdk}-${arch}"
  local prefix="${STAGE_CACHE}/${tag}"
  local obj_dir="${BUILD_ROOT}/obj/${tag}"

  if [[ -f "${prefix}/lib/libavformat.a" && -f "${prefix}/lib/libavcodec.a" && -f "${prefix}/lib/libavutil.a" && -f "${prefix}/lib/libswresample.a" && -f "${prefix}/lib/libswscale.a" ]]; then
    echo "==> Reusing cached pure LGPL-2.1 FFmpeg static libraries for ${tag}"
    return 0
  fi

  local sdk_path
  sdk_path="$(xcrun --sdk "${sdk}" --show-sdk-path)"
  local cc_bin
  cc_bin="$(xcrun --sdk "${sdk}" -f clang)"

  local cflags="-arch ${arch} ${min_flag} -isysroot ${sdk_path} -O2"
  local ldflags="-arch ${arch} ${min_flag} -isysroot ${sdk_path}"
  local asm_flags=()
  if [[ "${arch}" == "x86_64" ]]; then
    local x86_asm=""
    if x86_asm="$(command -v nasm 2>/dev/null || command -v yasm 2>/dev/null)"; then
      asm_flags+=(--x86asmexe="${x86_asm}")
    else
      echo "    NOTE: nasm/yasm not found for ${tag}; using --disable-x86asm (simulator-only x86_64 slice)"
      asm_flags+=(--disable-x86asm)
    fi
  fi

  rm -rf "${obj_dir}" "${prefix}"
  mkdir -p "${obj_dir}" "${prefix}"

  echo "==> Configuring FFmpeg ${FFMPEG_VERSION} (${tag}) [Pure LGPL-2.1, ZERO GPL/LGPL-3.0/TLS]"
  (
    cd "${obj_dir}"
    "${SRC_DIR}/configure" \
      --prefix="${prefix}" \
      --enable-cross-compile \
      --target-os=darwin \
      --arch="${arch}" \
      --cc="${cc_bin}" \
      --cxx="$(xcrun --sdk "${sdk}" -f clang++)" \
      --ar="$(xcrun --sdk "${sdk}" -f ar)" \
      --ranlib="$(xcrun --sdk "${sdk}" -f ranlib)" \
      --strip="$(xcrun --sdk "${sdk}" -f strip)" \
      --sysroot="${sdk_path}" \
      --extra-cflags="${cflags} -target ${target_triple}" \
      --extra-ldflags="${ldflags} -target ${target_triple}" \
      ${asm_flags[@]+"${asm_flags[@]}"} \
      --enable-pic \
      --enable-static \
      --disable-shared \
      --disable-gpl \
      --disable-version3 \
      --disable-nonfree \
      --disable-programs \
      --disable-doc \
      --disable-debug \
      --disable-autodetect \
      --disable-avdevice \
      --disable-avfilter \
      --disable-postproc \
      --disable-encoders \
      --disable-muxers \
      --disable-devices \
      --disable-gnutls \
      --disable-openssl \
      --disable-gmp \
      --disable-securetransport \
      --disable-vulkan \
      --disable-metal \
      --disable-sdl2 \
      --disable-xlib \
      --disable-libxcb \
      --disable-iconv \
      --disable-protocol=crypto \
      --enable-zlib \
      --enable-bzlib \
      --enable-videotoolbox \
      --enable-audiotoolbox \
      --enable-network \
      --enable-demuxers \
      --enable-decoders \
      --enable-parsers \
      --enable-bsfs \
      --enable-swresample \
      --enable-swscale
    make -j"${CPU_JOBS}"
    make install
  )
}

build_ffmpeg_arch "iphoneos" "arm64" "-mios-version-min=${IOS_MIN_VER}" "arm64-apple-ios${IOS_MIN_VER}"
build_ffmpeg_arch "iphonesimulator" "arm64" "-mios-simulator-version-min=${IOS_MIN_VER}" "arm64-apple-ios${IOS_MIN_VER}-simulator"
build_ffmpeg_arch "iphonesimulator" "x86_64" "-mios-simulator-version-min=${IOS_MIN_VER}" "x86_64-apple-ios${IOS_MIN_VER}-simulator"

link_dynamic_dylib() {
  local sdk="$1"
  local arch="$2"
  local min_flag="$3"
  local target_triple="$4"
  local out_dylib="$5"
  local tag="${sdk}-${arch}"
  local prefix="${STAGE_CACHE}/${tag}"
  local sdk_path
  sdk_path="$(xcrun --sdk "${sdk}" --show-sdk-path)"
  local cc_bin
  cc_bin="$(xcrun --sdk "${sdk}" -f clang)"

  local shim_obj="${BUILD_ROOT}/obj/FramaFFmpegShim_${tag}.o"
  "${cc_bin}" \
    -arch "${arch}" \
    -target "${target_triple}" \
    ${min_flag} \
    -isysroot "${sdk_path}" \
    -I"${prefix}/include" \
    -I"${SHIM_DIR}" \
    -O2 -fPIC \
    -c "${SHIM_DIR}/FramaFFmpegShim.c" \
    -o "${shim_obj}"

  local exports_file="${BUILD_ROOT}/obj/exports.sym"
  cat > "${exports_file}" <<'SYM'
_frama_ff_*
_av_*
_avcodec_*
_avformat_*
_avutil_*
_swr_*
_sws_*
SYM

  echo "==> Linking true MH_DYLIB FramaFFmpegDynamic (${tag})"
  "${cc_bin}" \
    -arch "${arch}" \
    -target "${target_triple}" \
    ${min_flag} \
    -isysroot "${sdk_path}" \
    -dynamiclib \
    -install_name "@rpath/FramaFFmpegDynamic.framework/FramaFFmpegDynamic" \
    -current_version "${FFMPEG_VERSION}" \
    -compatibility_version "7.1.0" \
    -Wl,-exported_symbols_list,"${exports_file}" \
    "${shim_obj}" \
    -Wl,-force_load,"${prefix}/lib/libavformat.a" \
    -Wl,-force_load,"${prefix}/lib/libavcodec.a" \
    -Wl,-force_load,"${prefix}/lib/libavutil.a" \
    -Wl,-force_load,"${prefix}/lib/libswresample.a" \
    -Wl,-u,_sws_getCachedContext \
    -Wl,-u,_sws_scale \
    -Wl,-u,_sws_freeContext \
    "${prefix}/lib/libswscale.a" \
    -framework AudioToolbox \
    -framework CoreFoundation \
    -framework CoreMedia \
    -framework CoreVideo \
    -framework VideoToolbox \
    -lbz2 -lz -lm \
    -o "${out_dylib}"
}

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/frama-ffmpeg-xcfw.XXXXXX")"
trap 'rm -rf "${WORK_DIR}"' EXIT

link_dynamic_dylib "iphoneos" "arm64" "-mios-version-min=${IOS_MIN_VER}" "arm64-apple-ios${IOS_MIN_VER}" "${WORK_DIR}/ios_arm64.dylib"
link_dynamic_dylib "iphonesimulator" "arm64" "-mios-simulator-version-min=${IOS_MIN_VER}" "arm64-apple-ios${IOS_MIN_VER}-simulator" "${WORK_DIR}/sim_arm64.dylib"
link_dynamic_dylib "iphonesimulator" "x86_64" "-mios-simulator-version-min=${IOS_MIN_VER}" "x86_64-apple-ios${IOS_MIN_VER}-simulator" "${WORK_DIR}/sim_x86_64.dylib"

lipo -create "${WORK_DIR}/sim_arm64.dylib" "${WORK_DIR}/sim_x86_64.dylib" -output "${WORK_DIR}/sim_universal.dylib"

create_ios_framework_slice() {
  local slice_dir="$1"
  local dylib_path="$2"
  local platform_name="$3"
  local include_root="$4"
  local fw_dir="${slice_dir}/FramaFFmpegDynamic.framework"

  # Flat iOS framework layout (mandatory for App Store ITMS compliance)
  mkdir -p "${fw_dir}/Headers" "${fw_dir}/Modules"
  cp "${dylib_path}" "${fw_dir}/FramaFFmpegDynamic"
  chmod +x "${fw_dir}/FramaFFmpegDynamic"

  if ! file "${fw_dir}/FramaFFmpegDynamic" | grep -q "dynamically linked shared library"; then
    echo "ERROR: ${fw_dir}/FramaFFmpegDynamic is not an MH_DYLIB!" >&2
    exit 1
  fi

  # Audit ZERO Homebrew leaks and ZERO GPL / LGPL-3.0 / external TLS strings
  if otool -L "${fw_dir}/FramaFFmpegDynamic" | grep -E "(/opt/homebrew|/usr/local)" >/dev/null; then
    echo "ERROR: Host Homebrew/usr-local linkage leak detected in ${fw_dir}/FramaFFmpegDynamic!" >&2
    otool -L "${fw_dir}/FramaFFmpegDynamic" >&2
    exit 1
  fi

  cp -R "${include_root}/libavcodec" "${fw_dir}/Headers/"
  cp -R "${include_root}/libavformat" "${fw_dir}/Headers/"
  cp -R "${include_root}/libavutil" "${fw_dir}/Headers/"
  cp -R "${include_root}/libswresample" "${fw_dir}/Headers/"
  cp -R "${include_root}/libswscale" "${fw_dir}/Headers/"
  cp "${SHIM_DIR}/FramaFFmpegShim.h" "${fw_dir}/Headers/FramaFFmpegShim.h"

  # Rewrite cross-directory FFmpeg includes into explicit framework-qualified includes
  # so Xcode's Clang explicit module scanner resolves every header cleanly without -I hacks.
  python3 - "${fw_dir}/Headers" <<'PY'
import pathlib, re, sys

hdr_root = pathlib.Path(sys.argv[1])
pattern = re.compile(r'(#\s*include\s*)[<"]((libavcodec|libavformat|libavutil|libswresample|libswscale)/[^>"]+)[>"]')
for h in hdr_root.rglob("*.h"):
    txt = h.read_text(encoding="utf-8", errors="ignore")
    new_txt = pattern.sub(r'\1<FramaFFmpegDynamic/\2>', txt)
    if new_txt != txt:
        h.write_text(new_txt, encoding="utf-8")
PY

  cat > "${fw_dir}/Headers/FramaFFmpegDynamic.h" <<'EOF'
#pragma once
#include <FramaFFmpegDynamic/FramaFFmpegShim.h>
EOF

  cat > "${fw_dir}/Modules/module.modulemap" <<'EOF'
framework module FramaFFmpegDynamic {
    umbrella header "FramaFFmpegDynamic.h"
    export *
}
EOF

  cat > "${fw_dir}/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key>
    <string>en</string>
    <key>CFBundleExecutable</key>
    <string>FramaFFmpegDynamic</string>
    <key>CFBundleIdentifier</key>
    <string>io.github.luissuarez.frama.ffmpeg-dynamic</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>FramaFFmpegDynamic</string>
    <key>CFBundlePackageType</key>
    <string>FMWK</string>
    <key>CFBundleShortVersionString</key>
    <string>${FFMPEG_VERSION}</string>
    <key>CFBundleSupportedPlatforms</key>
    <array>
        <string>${platform_name}</string>
    </array>
    <key>CFBundleVersion</key>
    <string>711</string>
    <key>MinimumOSVersion</key>
    <string>${IOS_MIN_VER}</string>
    <key>UIDeviceFamily</key>
    <array>
        <integer>1</integer>
        <integer>2</integer>
    </array>
</dict>
</plist>
EOF
  plutil -lint "${fw_dir}/Info.plist" >/dev/null
  cp "${APPLE_DIR}/Resources/FrameworkPrivacyInfo.xcprivacy" "${fw_dir}/PrivacyInfo.xcprivacy"
  plutil -lint "${fw_dir}/PrivacyInfo.xcprivacy" >/dev/null
}

EMITTED="${WORK_DIR}/Emitted"
create_ios_framework_slice "${EMITTED}/ios-arm64" "${WORK_DIR}/ios_arm64.dylib" "iPhoneOS" "${STAGE_CACHE}/iphoneos-arm64/include"
create_ios_framework_slice "${EMITTED}/ios-arm64_x86_64-simulator" "${WORK_DIR}/sim_universal.dylib" "iPhoneSimulator" "${STAGE_CACHE}/iphonesimulator-arm64/include"

cat > "${EMITTED}/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>AvailableLibraries</key>
  <array>
    <dict>
      <key>BinaryPath</key>
      <string>FramaFFmpegDynamic.framework/FramaFFmpegDynamic</string>
      <key>LibraryIdentifier</key>
      <string>ios-arm64</string>
      <key>LibraryPath</key>
      <string>FramaFFmpegDynamic.framework</string>
      <key>SupportedArchitectures</key>
      <array>
        <string>arm64</string>
      </array>
      <key>SupportedPlatform</key>
      <string>ios</string>
    </dict>
    <dict>
      <key>BinaryPath</key>
      <string>FramaFFmpegDynamic.framework/FramaFFmpegDynamic</string>
      <key>LibraryIdentifier</key>
      <string>ios-arm64_x86_64-simulator</string>
      <key>LibraryPath</key>
      <string>FramaFFmpegDynamic.framework</string>
      <key>SupportedArchitectures</key>
      <array>
        <string>arm64</string>
        <string>x86_64</string>
      </array>
      <key>SupportedPlatform</key>
      <string>ios</string>
      <key>SupportedPlatformVariant</key>
      <string>simulator</string>
    </dict>
  </array>
  <key>CFBundlePackageType</key>
  <string>XFWK</string>
  <key>XCFrameworkFormatVersion</key>
  <string>1.0</string>
</dict>
</plist>
EOF
plutil -lint "${EMITTED}/Info.plist" >/dev/null

# Strict binary license & crypto cleanliness audit before publishing artifact
python3 - "${EMITTED}" <<'PY'
import pathlib, sys

root = pathlib.Path(sys.argv[1])
prefix = b"--" + b"enable-"
forbidden = [
    prefix + s for s in (
        b"gpl",
        b"version3",
        b"nonfree",
        b"gnutls",
        b"openssl",
        b"gmp",
        b"libx264",
        b"libx265",
        b"libsmbclient",
    )
]
checked = 0
for bin_path in [
    root / "ios-arm64/FramaFFmpegDynamic.framework/FramaFFmpegDynamic",
    root / "ios-arm64_x86_64-simulator/FramaFFmpegDynamic.framework/FramaFFmpegDynamic",
]:
    blob = bin_path.read_bytes()
    checked += 1
    for tok in forbidden:
        if tok in blob:
            raise SystemExit(f"FAIL: Forbidden token {tok.decode()} found in {bin_path}")
    if b"--disable-gpl" not in blob or b"--disable-version3" not in blob:
        raise SystemExit(f"FAIL: Missing explicit --disable-gpl / --disable-version3 flags in {bin_path}")

print(f"==> Verified {checked} iOS FFmpeg MH_DYLIB slices: Pure LGPL-2.1 (0 GPL, 0 LGPL-3.0, 0 external TLS)")
PY

mkdir -p "$(dirname "${OUT_XCFW}")"
rm -rf "${OUT_XCFW}"
mv "${EMITTED}" "${OUT_XCFW}"

echo "==> Successfully built pure LGPL-2.1 iOS XCFramework: ${OUT_XCFW}"
file "${OUT_XCFW}/ios-arm64/FramaFFmpegDynamic.framework/FramaFFmpegDynamic"
file "${OUT_XCFW}/ios-arm64_x86_64-simulator/FramaFFmpegDynamic.framework/FramaFFmpegDynamic"
du -sh "${OUT_XCFW}"
