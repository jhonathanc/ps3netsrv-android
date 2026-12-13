#include "ui.h"

#include <malloc.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <rsx/rsx.h>
#include <sys/systime.h>
#include <sysutil/sysutil.h>
#include <sysutil/video.h>

typedef struct {
    unsigned code;
    unsigned offset;
    unsigned char width, height;
    signed char left, top;
    unsigned char advance;
} Glyph;

typedef struct {
    const Glyph *glyphs;
    const unsigned char *atlas;
    unsigned count;
} Font;

#include "ui_assets.h"

#define HOST_BYTES (1u << 20)
#define COMMAND_BYTES (64u << 10)
#define STARTUP_POLLS 1500
/* The LV2 video output state uses 0 for enabled, 1 for disabled, and 2 for preparing. */
#define OUTPUT_STATE_ENABLED 0u
#define CACHE_LINE_BYTES 128u
#define UPLOAD_LABEL 254u
#define OPAQUE UINT32_C(0xff000000)
#define BASE_WIDTH 1280
#define BASE_HEIGHT 720
#define BACKGROUND UINT32_C(0x10151d)
#define PANEL UINT32_C(0x171f2b)
#define BORDER UINT32_C(0x313d4c)
#define TEXT UINT32_C(0xf4f7fa)
#define LABEL UINT32_C(0xbac8d8)
#define BLUE UINT32_C(0x62adff)
#define AREA UINT32_C(0x203652)
#define YELLOW UINT32_C(0xfbc65c)
#define GREEN UINT32_C(0x53e39b)
#define RED UINT32_C(0xff8b8b)

typedef uint32_t Color;
typedef enum { ALIGN_LEFT, ALIGN_CENTER, ALIGN_RIGHT } Align;

static gcmContextData *context;
static void *hostMemory;
static Color *buffers[2], *canvas;
static uint32_t canvasOffset, bufferOffsets[2];
static volatile uint32_t *uploadDone;
static unsigned width, height, pitch, nextBuffer;
static bool canvasMapped, needsUpload[2], flipPending;
static float sx, sy, textScale;
static const UiLocale *locale = &uiLocales[SYSUTIL_LANG_ENGLISH_US];

static const char *tr(UiMessage message)
{
    return locale->messages[message];
}

static const UiLocale *localeForSystemLanguage(int language)
{
    if ((unsigned) language < sizeof(uiLocales) / sizeof(*uiLocales) && uiLocales[language].tag)
        return &uiLocales[language];
    return &uiLocales[SYSUTIL_LANG_ENGLISH_US];
}

static void formatNumber(char *out, size_t length, const char *format, ...)
    __attribute__((format(printf, 3, 4)));

static void formatNumber(char *out, size_t length, const char *format, ...)
{
    va_list args;
    va_start(args, format);
    vsnprintf(out, length, format, args);
    va_end(args);
    if (locale->decimal == '.' || length < 3 || !out[0])
        return;
    for (char *p = out + 1; *p && p[1]; ++p) {
        if (*p == '.' && p[-1] >= '0' && p[-1] <= '9' && p[1] >= '0' && p[1] <= '9')
            *p = locale->decimal;
    }
}

static void rectangle(int x, int y, int w, int h, Color color)
{
    unsigned left = (unsigned) (x * sx), right = (unsigned) ((x + w) * sx);
    unsigned top = (unsigned) (y * sy), bottom = (unsigned) ((y + h) * sy);
    if (right > width)
        right = width;
    if (bottom > height)
        bottom = height;
    for (unsigned row = top; row < bottom; ++row) {
        Color *pixel = canvas + row * width + left;
        for (unsigned column = left; column < right; ++column)
            *pixel++ = OPAQUE | color;
    }
}

static void segment(int ax, int ay, int bx, int by, int thickness, Color color)
{
    int dx = abs(bx - ax), dy = abs(by - ay);
    int steps = dx > dy ? dx : dy;
    if (!steps)
        steps = 1;
    for (int step = 0; step <= steps; ++step)
        rectangle(ax + (bx - ax) * step / steps, ay + (by - ay) * step / steps,
                  thickness, thickness, color);
}

static unsigned nextCodepoint(const char **text)
{
    const unsigned char *cursor = (const unsigned char *) *text;
    unsigned code = *cursor++;
    *text = (const char *) cursor;
    if (code < 0x80)
        return code;
    unsigned remaining, mask;
    if ((code & 0xe0u) == 0xc0u) {
        remaining = 1;
        mask = 0x1f;
    } else if ((code & 0xf0u) == 0xe0u) {
        remaining = 2;
        mask = 0x0f;
    } else if ((code & 0xf8u) == 0xf0u) {
        remaining = 3;
        mask = 0x07;
    } else {
        return '?';
    }
    code &= mask;
    while (remaining--) {
        if ((*cursor & 0xc0u) != 0x80u)
            return '?';
        code = (code << 6) | (*cursor++ & 0x3fu);
    }
    *text = (const char *) cursor;
    return code;
}

static const Glyph *findGlyph(const Font *font, unsigned code)
{
    unsigned left = 0, right = font->count;
    while (left < right) {
        unsigned mid = left + (right - left) / 2;
        const Glyph *glyph = &font->glyphs[mid];
        if (glyph->code < code)
            left = mid + 1;
        else if (glyph->code > code)
            right = mid;
        else
            return glyph;
    }
    return NULL;
}

static const Glyph *glyphFor(unsigned code, bool bold, const Font **font)
{
    *font = &fontsCommon[bold];
    if (code >= 32 && code <= 126)
        return &(*font)->glyphs[code - 32];
    const Glyph *glyph = findGlyph(*font, code);
    if (glyph)
        return glyph;
    if (locale->fonts) {
        const Font *local = &locale->fonts[bold];
        glyph = findGlyph(local, code);
        if (glyph) {
            *font = local;
            return glyph;
        }
    }
    return &(*font)->glyphs['?' - 32];
}

static Color blend(Color front, Color back, unsigned alpha)
{
    unsigned inv = 255u - alpha;
    Color rb = ((((front & 0xff00ff) * alpha) + ((back & 0xff00ff) * inv)) >> 8) & 0xff00ff;
    Color g = ((((front & 0x00ff00) * alpha) + ((back & 0x00ff00) * inv)) >> 8) & 0x00ff00;
    return rb | g;
}

static void text(int x, int baseline, int size, bool bold, Align align, Color color, const char *value)
{
    const Font *font;
    float scale = size * textScale / FONT_SOURCE_SIZE;
    float px = x * sx;
    int py = (int) (baseline * sy);
    if (align != ALIGN_LEFT) {
        unsigned advance = 0;
        for (const char *cursor = value; *cursor;)
            advance += glyphFor(nextCodepoint(&cursor), bold, &font)->advance;
        px -= advance * scale / (align == ALIGN_CENTER ? 2 : 1);
    }
    while (*value) {
        const Glyph *glyph = glyphFor(nextCodepoint(&value), bold, &font);
        int left = (int) (px + glyph->left * scale);
        int top = py + (int) lroundf(glyph->top * scale);
        unsigned w = (unsigned) (glyph->width * scale + 0.5f);
        unsigned h = (unsigned) (glyph->height * scale + 0.5f);
        for (unsigned gy = 0; gy < h; ++gy) {
            unsigned ay = gy * glyph->height / h;
            unsigned row = (unsigned) (top + (int) gy);
            if (row >= height)
                continue;
            for (unsigned gx = 0; gx < w; ++gx) {
                unsigned column = (unsigned) (left + (int) gx);
                if (column >= width)
                    continue;
                unsigned index = ay * glyph->width + gx * glyph->width / w;
                unsigned packed = font->atlas[glyph->offset + index / 2u];
                unsigned alpha = ((index & 1u) ? packed & 15u : packed >> 4) * 17u;
                Color *destination = &canvas[row * width + column];
                if (alpha)
                    *destination = OPAQUE | (alpha == 255 ? color : blend(color, *destination, alpha));
            }
        }
        px += glyph->advance * scale;
    }
}

static const char *modeName(BenchMode mode)
{
    switch (mode) {
        case MODE_SEQUENTIAL: return tr(MSG_SEQUENTIAL);
        case MODE_RANDOM: return tr(MSG_RANDOM);
        case MODE_MIXED: return tr(MSG_MIXED);
        case MODE_BLOCKS: return tr(MSG_BLOCKS);
        case MODE_LATENCY: return tr(MSG_LATENCY);
        case MODE_BLURAY: return tr(MSG_BLURAY);
        case MODE_STABILITY: return tr(MSG_STABILITY);
        default: return "";
    }
}

static const char *statusName(BenchState state, bool stopping, bool stalled)
{
    if (stopping)
        return tr(MSG_STOPPING);
    if (stalled)
        return tr(MSG_WAITING);
    switch (state) {
        case BENCH_IDLE: return tr(MSG_READY);
        case BENCH_OPENING: return tr(MSG_OPENING);
        case BENCH_WARMUP: return tr(MSG_WARMUP);
        case BENCH_RUNNING: return tr(MSG_MEASURING);
        case BENCH_COMPLETE: return tr(MSG_COMPLETE);
        case BENCH_STOPPED: return tr(MSG_STOPPED);
        case BENCH_ERROR: return tr(MSG_DISC_ERROR);
        default: return "";
    }
}

static void durationLabel(char *out, size_t length, unsigned seconds)
{
    if (!seconds)
        formatNumber(out, length, "%s", tr(MSG_UNLIMITED));
    else if (seconds < 60)
        formatNumber(out, length, tr(MSG_SECONDS), seconds);
    else
        formatNumber(out, length, tr(MSG_MINUTES), seconds / 60);
}

static void timeLabel(char *out, size_t length, uint64_t seconds)
{
    formatNumber(out, length, "%02llu:%02u:%02u", (unsigned long long) (seconds / 3600u),
             (unsigned) (seconds % 3600u / 60u), (unsigned) (seconds % 60u));
}

static void bytesLabel(char *out, size_t length, uint64_t bytes)
{
    if (bytes >= UINT64_C(1000000000))
        formatNumber(out, length, "%.3f GB", bytes / 1000000000.0);
    else
        formatNumber(out, length, "%.2f MB", bytes / 1000000.0);
}

static bool hasResult(const BenchReport *report)
{
    return report->elapsedUs > 0;
}

static void gauge(void)
{
    int previousX = 0, previousY = 0;
    for (int angle = 145; angle <= 395; angle += 5) {
        float degrees = angle * 0.0174532925f;
        int x = 80 + (int) lroundf(20 * cosf(degrees));
        int y = 73 + (int) lroundf(20 * sinf(degrees));
        if (angle != 145)
            segment(previousX, previousY, x, y, 3, BLUE);
        previousX = x;
        previousY = y;
    }
    segment(80, 73, 91, 60, 3, TEXT);
    rectangle(79, 72, 5, 5, TEXT);
}

static void header(const BenchReport *report, BenchMode mode, unsigned seconds, bool stopping, bool stalled)
{
    gauge();
    text(119, 71, 30, true, ALIGN_LEFT, TEXT, tr(MSG_TITLE));
    text(120, 101, 19, false, ALIGN_LEFT, LABEL, modeName(mode));
    Color color = report->state == BENCH_ERROR ? RED : report->state == BENCH_RUNNING ? GREEN : LABEL;
    text(1224, 70, 21, true, ALIGN_RIGHT, color, statusName(report->state, stopping, stalled));
    char duration[32];
    durationLabel(duration, sizeof(duration), seconds);
    text(1224, 101, 19, false, ALIGN_RIGHT, LABEL, duration);
    rectangle(54, 118, 1172, 1, BORDER);
}

static void graph(const BenchReport *report, unsigned duration, bool stalled)
{
    const int left = 132, right = 1180, top = 260, bottom = 427;
    const int chartW = right - left, chartH = bottom - top;
    rectangle(54, 135, 1172, 333, PANEL);
    text(640, 162, 16, true, ALIGN_CENTER, LABEL, tr(MSG_INSTANTANEOUS));
    char value[96];
    if (report->historyCount || stalled)
        formatNumber(value, sizeof(value), "%.2f Mbps", stalled ? 0.0 : report->currentMbps);
    else
        formatNumber(value, sizeof(value), "-- Mbps");
    text(640, 210, 44, true, ALIGN_CENTER, BLUE, value);
    if (report->historyCount || stalled)
        formatNumber(value, sizeof(value), "%.2f MB/s", stalled ? 0.0 : report->currentMbps / 8.0);
    else
        formatNumber(value, sizeof(value), "-- MB/s");
    text(640, 238, 19, true, ALIGN_CENTER, TEXT, value);

    double peak = REFERENCE_MBPS;
    for (unsigned i = 0; i < report->historyCount; ++i) {
        double mbps = report->history[(report->historyBegin + i) % HISTORY_SIZE];
        if (mbps > peak)
            peak = mbps;
    }
    int step = peak <= 170 ? 25 : peak <= 380 ? 50 : peak <= 800 ? 100 : (int) ceil(peak / 800.0) * 100;
    int scale = step * ((int) (peak * 1.05) / step + 1);
    bool ended = report->state == BENCH_COMPLETE || report->state == BENCH_STOPPED || report->state == BENCH_ERROR;
    uint64_t elapsedSamples = (report->elapsedUs + (ended ? SECOND_US - 1 : 0)) / SECOND_US;
    unsigned span = duration && duration < HISTORY_SIZE ? duration : HISTORY_SIZE;
    if (report->historyCount > span)
        span = report->historyCount;
    uint64_t firstSecond = elapsedSamples > span ? elapsedSamples - span : 0;
    int previousX = left, previousY = bottom;
    int coordsX[HISTORY_SIZE], coordsY[HISTORY_SIZE];
    for (unsigned i = 0; i < report->historyCount; ++i) {
        int x = left + (int) ((uint64_t) chartW * (i + 1u) / span);
        int y = bottom - (int) (report->history[(report->historyBegin + i) % HISTORY_SIZE] * chartH / scale);
        coordsX[i] = x;
        coordsY[i] = y;
        int dx = x - previousX;
        for (int column = 0; column < dx; ++column) {
            int barY = i == 0 ? y : previousY + (y - previousY) * column / dx;
            rectangle(previousX + column, barY, 1, bottom - barY, AREA);
        }
        previousX = x;
        previousY = y;
    }
    for (int speed = 0; speed <= scale; speed += step) {
        int y = bottom - speed * chartH / scale;
        rectangle(left, y, chartW, 1, BORDER);
        formatNumber(value, sizeof(value), "%d", speed);
        text(left - 12, y + 5, 16, false, ALIGN_RIGHT, LABEL, value);
    }
    int referenceY = bottom - (int) (REFERENCE_MBPS * chartH / scale);
    for (int x = left; x < right - 7; x += 15)
        rectangle(x, referenceY, 8, 2, YELLOW);
    for (unsigned i = 1; i < report->historyCount; ++i)
        segment(coordsX[i - 1], coordsY[i - 1], coordsX[i], coordsY[i], 3, BLUE);
    if (report->historyCount > 0)
        rectangle(previousX - 2, previousY - 2, 7, 7, BLUE);
    rectangle(right - 202, referenceY - 24, 203, 23, PANEL);
    text(right - 3, referenceY - 7, 16, true, ALIGN_RIGHT, YELLOW, "Blu-ray 2x   72 Mbps");
    formatNumber(value, sizeof(value), "%llus", (unsigned long long) firstSecond);
    text(left, bottom + 25, 16, false, ALIGN_LEFT, LABEL, value);
    formatNumber(value, sizeof(value), "%llus", (unsigned long long) (firstSecond + span));
    text(right, bottom + 25, 16, false, ALIGN_RIGHT, LABEL, value);
}

static void stat(int x, int baseline, const char *name, const char *value, Color color)
{
    text(x, baseline, 17, false, ALIGN_LEFT, LABEL, name);
    text(x, baseline + 28, 22, true, ALIGN_LEFT, color, value);
}

static void statistics(const BenchReport *report)
{
    rectangle(54, 483, 698, 143, PANEL);
    char value[48];
    double avg = benchAverageMbps(report);
    formatNumber(value, sizeof(value), hasResult(report) ? "%.2f Mbps" : "-- Mbps", avg);
    stat(76, 510, tr(MSG_AVERAGE), value, TEXT);
    formatNumber(value, sizeof(value), report->historyCount ? "%.2f Mbps" : "-- Mbps", report->maxMbps);
    stat(304, 510, tr(MSG_MAXIMUM), value, TEXT);
    formatNumber(value, sizeof(value), report->historyCount ? "%.2f Mbps" : "-- Mbps", report->minMbps);
    stat(532, 510, tr(MSG_MINIMUM), value, TEXT);
    bytesLabel(value, sizeof(value), report->bytes);
    stat(76, 577, tr(MSG_TRANSFERRED), value, TEXT);
    timeLabel(value, sizeof(value), report->elapsedUs / SECOND_US);
    stat(304, 577, tr(MSG_ELAPSED), value, TEXT);
    formatNumber(value, sizeof(value), "%llu", (unsigned long long) (report->errors + report->warmupErrors));
    stat(532, 577, tr(MSG_ERRORS), value, report->errors || report->warmupErrors ? RED : GREEN);
}

static void comparison(const BenchReport *report)
{
    double avg = benchAverageMbps(report);
    double peak = avg > REFERENCE_MBPS ? avg : REFERENCE_MBPS;
    bool result = hasResult(report);
    rectangle(768, 483, 458, 143, PANEL);
    text(790, 508, 15, true, ALIGN_LEFT, LABEL, tr(MSG_REFERENCE));
    text(790, 537, 17, false, ALIGN_LEFT, TEXT, tr(MSG_ISO_RATE));
    char value[96];
    formatNumber(value, sizeof(value), result ? "%.2f Mbps" : "-- Mbps", avg);
    text(1202, 537, 17, true, ALIGN_RIGHT, TEXT, value);
    rectangle(790, 543, 412, 5, BORDER);
    rectangle(790, 543, (int) (412 * avg / peak), 5, BLUE);
    text(790, 568, 17, false, ALIGN_LEFT, TEXT, "Blu-ray 2x");
    text(1202, 568, 17, true, ALIGN_RIGHT, TEXT, "72 Mbps");
    rectangle(790, 574, 412, 5, BORDER);
    rectangle(790, 574, (int) (412 * REFERENCE_MBPS / peak), 5, YELLOW);
    if (result) {
        formatNumber(value, sizeof(value), "%+.1f%%   ·   Blu-ray %.2fx", 100 * (avg / REFERENCE_MBPS - 1), avg / 36);
        text(997, 609, 21, true, ALIGN_CENTER, avg >= REFERENCE_MBPS ? GREEN : YELLOW, value);
    }
}

static void summary(const BenchReport *report, BenchMode mode)
{
    rectangle(54, 135, 1172, 491, PANEL);
    text(78, 177, 30, true, ALIGN_LEFT, TEXT, tr(MSG_RESULTS));
    text(78, 206, 17, false, ALIGN_LEFT, LABEL,
         tr(MSG_SUMMARY_CACHE));
    char value[128];
    double avg = benchAverageMbps(report);
    formatNumber(value, sizeof(value), hasResult(report) ? "%.2f Mbps / %.2f MB/s" : "--", avg, avg / 8);
    stat(78, 245, tr(MSG_AVERAGE), value, BLUE);
    double below = report->elapsedUs ? 100.0 * report->belowUs / report->elapsedUs : 0;
    formatNumber(value, sizeof(value), report->historyCount ? "%.1f%%" : "--", below);
    stat(446, 245, tr(MSG_TIME_BELOW), value, YELLOW);
    formatNumber(value, sizeof(value), "%llu", (unsigned long long) report->operations);
    stat(877, 245, tr(MSG_READ_OPS), value, TEXT);

    double latency = report->operations ? report->latencySumUs / (1000.0 * report->operations) : 0;
    formatNumber(value, sizeof(value), report->operations ? "%.2f / %.2f ms" : "--",
             latency, report->latencyMaxUs / 1000.0);
    stat(78, 312, tr(MSG_AVG_MAX_LATENCY), value, TEXT);
    formatNumber(value, sizeof(value), report->operations ? "%.2f / %.2f ms" : "--",
             report->latencyP95Us / 1000.0, report->latencyP99Us / 1000.0);
    stat(446, 312, tr(MSG_PERCENTILES), value, TEXT);
    formatNumber(value, sizeof(value), "%llu / %llu", (unsigned long long) report->errors,
             (unsigned long long) report->warmupErrors);
    stat(877, 312, tr(MSG_ERRORS_WARMUP), value, TEXT);

    rectangle(78, 365, 1124, 1, BORDER);
    if (mode == MODE_BLOCKS) {
        text(78, 397, 17, true, ALIGN_LEFT, LABEL,
             tr(MSG_SIZE_NOTE));
        for (unsigned i = 0; i < BLOCK_COUNT; ++i) {
            int x = 78 + i % 3 * 368;
            int y = 427 + i / 3 * 43;
            unsigned bytes = blockSizes[i], divisor = bytes >= (1u << 20) ? 1u << 20 : 1u << 10;
            double speed = report->blockUs[i] ? 8.0 * report->blockBytes[i] / report->blockUs[i] : 0;
            formatNumber(value, sizeof(value), "%u %s    %.2f Mbps", bytes / divisor,
                     divisor == (1u << 20) ? "MiB" : "KiB", speed);
            text(x, y, 23, true, ALIGN_LEFT, report->blockUs[i] ? TEXT : LABEL, value);
        }
    } else if (mode == MODE_BLURAY) {
        text(78, 397, 17, true, ALIGN_LEFT, LABEL,
             tr(MSG_PLAYBACK));
        formatNumber(value, sizeof(value), "%.3f s", report->underrunUs / 1000000.0);
        stat(78, 429, tr(MSG_BUFFER_EMPTY), value, TEXT);
        formatNumber(value, sizeof(value), "%llu / %llu", (unsigned long long) report->interruptions,
                 (unsigned long long) report->lateReads);
        stat(446, 429, tr(MSG_INTERRUPTIONS), value, TEXT);
        formatNumber(value, sizeof(value), "%.2f / %.2f MB", report->deficitBytes / 1000000.0,
                 report->bufferedBytes / 1000000.0);
        stat(877, 429, tr(MSG_DEFICIT), value, TEXT);
    } else {
        unsigned bytes = report->requestedBytes;
        if (bytes)
            formatNumber(value, sizeof(value), "%u KiB", bytes >> 10);
        else
            formatNumber(value, sizeof(value), "--");
        stat(78, 397, tr(MSG_BLOCK), value, TEXT);
        formatNumber(value, sizeof(value), hasResult(report) ? "%.1f%%" : "--", 100 * avg / REFERENCE_MBPS);
        stat(446, 397, tr(MSG_NOMINAL), value, TEXT);
        bytesLabel(value, sizeof(value), report->bytes);
        stat(877, 397, tr(MSG_TRANSFERRED), value, TEXT);
    }

    const char *note = tr(MSG_SUMMARY_LATENCY);
    if (report->lastError) {
        formatNumber(value, sizeof(value), "%s 0x%08x", tr(MSG_LAST_ERROR),
                 (unsigned) report->lastError);
        text(78, 524, 20, true, ALIGN_LEFT, RED, value);
    }
    text(78, 586, 17, false, ALIGN_LEFT, LABEL, note);
}

static void disc(int x, int y, int radius, Color color)
{
    for (int row = -radius; row <= radius; ++row) {
        int half = (int) sqrtf((float) (radius * radius - row * row));
        rectangle(x - half, y + row, 2 * half + 1, 1, color);
    }
}

typedef enum { PAD_CROSS, PAD_SQUARE, PAD_TRIANGLE, PAD_CIRCLE } FaceButton;

static void faceButton(int x, int y, FaceButton button, Color color, bool enabled)
{
    disc(x, y, 15, enabled ? LABEL : BORDER);
    disc(x, y, 13, PANEL);
    if (!enabled)
        color = blend(color, PANEL, 120);
    switch (button) {
        case PAD_CROSS:
            segment(x - 6, y - 6, x + 5, y + 5, 2, color);
            segment(x - 6, y + 5, x + 5, y - 6, 2, color);
            break;
        case PAD_SQUARE:
            rectangle(x - 6, y - 6, 13, 13, color);
            rectangle(x - 4, y - 4, 9, 9, PANEL);
            break;
        case PAD_TRIANGLE:
            segment(x - 1, y - 7, x - 7, y + 5, 2, color);
            segment(x - 1, y - 7, x + 6, y + 5, 2, color);
            rectangle(x - 7, y + 5, 15, 2, color);
            break;
        case PAD_CIRCLE:
            disc(x, y, 7, color);
            disc(x, y, 5, PANEL);
            break;
    }
}

static void controllerKey(int x, int y, int halfWidth, bool enabled)
{
    const int radius = 11;
    const int left = x - halfWidth + radius, right = x + halfWidth - radius;
    Color rim = enabled ? LABEL : BORDER;
    rectangle(left, y - radius, right - left, 2 * radius + 1, rim);
    disc(left, y, radius, rim);
    disc(right, y, radius, rim);
    rectangle(left, y - radius + 2, right - left, 2 * radius - 3, PANEL);
    disc(left, y, radius - 2, PANEL);
    disc(right, y, radius - 2, PANEL);
}

static void controllerHints(bool running, bool details)
{
    const int y = 686;
    const int baseline = y + 6;
    const int dpad = 470;
    Color secondary = running ? blend(LABEL, PANEL, 150) : TEXT;
    faceButton(78, y, PAD_CROSS, BLUE, true);
    text(102, baseline, 18, false, ALIGN_LEFT, TEXT,
         running ? tr(MSG_STOP) : tr(MSG_START));
    faceButton(274, y, PAD_SQUARE, UINT32_C(0xf5a3d5), !running);
    text(298, baseline, 18, false, ALIGN_LEFT, secondary, tr(MSG_MODE));
    controllerKey(dpad, y, 24, !running);
    segment(dpad - 9, y - 5, dpad - 14, y - 1, 2, secondary);
    segment(dpad - 14, y - 1, dpad - 9, y + 4, 2, secondary);
    segment(dpad + 8, y - 5, dpad + 13, y - 1, 2, secondary);
    segment(dpad + 13, y - 1, dpad + 8, y + 4, 2, secondary);
    rectangle(dpad, y - 6, 1, 13, BORDER);
    text(502, baseline, 18, false, ALIGN_LEFT, secondary, tr(MSG_DURATION));
    faceButton(666, y, PAD_TRIANGLE, GREEN, true);
    text(690, baseline, 18, false, ALIGN_LEFT, TEXT,
         details ? tr(MSG_DASHBOARD) : tr(MSG_RESULTS));
    controllerKey(862, y, 20, true);
    text(862, y + 5, 14, true, ALIGN_CENTER, TEXT, "R1");
    text(890, baseline, 18, false, ALIGN_LEFT, TEXT, tr(MSG_RESTART));
    faceButton(1058, y, PAD_CIRCLE, RED, true);
    text(1082, baseline, 18, false, ALIGN_LEFT, TEXT, tr(MSG_EXIT));
}

static void footer(const BenchReport *report, bool details)
{
    char value[192];
    if (report->state == BENCH_ERROR) {
        formatNumber(value, sizeof(value), "%s (0x%08x)",
                 tr(MSG_CHECK_DISC),
                 (unsigned) report->lastError);
    } else {
        const char *format = tr(MSG_FOOTER);
        double latency = report->operations ? report->latencySumUs / (1000.0 * report->operations) : 0;
        formatNumber(value, sizeof(value), format, latency);
    }
    text(54, 651, 17, false, ALIGN_LEFT, report->state == BENCH_ERROR ? RED : LABEL, value);
    rectangle(54, 663, 1172, 1, BORDER);
    bool running = report->state == BENCH_OPENING || report->state == BENCH_WARMUP || report->state == BENCH_RUNNING;
    controllerHints(running, details);
}

static bool waitForRsx(void)
{
    const unsigned labelIndex = 255;
    volatile uint32_t *label = gcmGetLabelAddress(labelIndex);
    if (!label)
        return false;
    *label = 0;
    rsxSetWriteBackendLabel(context, labelIndex, 1);
    rsxFlushBuffer(context);
    for (unsigned poll = 0; poll < STARTUP_POLLS; ++poll) {
        if (*label == 1)
            return true;
        sysUsleep(1000);
    }
    puts("PS3NetSrv video: RSX command queue timed out");
    return false;
}

static void clearBuffer(uint32_t offset)
{
    gcmSurface surface = {
        .colorFormat = GCM_SURFACE_A8R8G8B8,
        .colorTarget = GCM_SURFACE_TARGET_0,
        .colorLocation = {GCM_LOCATION_RSX, GCM_LOCATION_RSX, GCM_LOCATION_RSX, GCM_LOCATION_RSX},
        .colorOffset = {offset, 0, 0, 0},
        .colorPitch = {pitch, 64, 64, 64},
        .depthFormat = GCM_SURFACE_ZETA_Z24S8,
        .depthLocation = GCM_LOCATION_RSX,
        .depthOffset = offset,
        .depthPitch = pitch,
        .type = GCM_SURFACE_TYPE_LINEAR,
        .antiAlias = GCM_SURFACE_CENTER_1,
        .width = width,
        .height = height
    };
    rsxSetSurface(context, &surface);
    rsxSetScissor(context, 0, 0, width, height);
    rsxSetDepthTestEnable(context, 0);
    rsxSetColorMask(context, GCM_COLOR_MASK_R | GCM_COLOR_MASK_G | GCM_COLOR_MASK_B | GCM_COLOR_MASK_A);
    rsxSetClearColor(context, OPAQUE | BACKGROUND);
    rsxClearSurface(context, GCM_CLEAR_R | GCM_CLEAR_G | GCM_CLEAR_B | GCM_CLEAR_A);
}

static bool supports1080p(const videoDisplayMode *current)
{
    if (current->resolution == VIDEO_RESOLUTION_1080 && current->scanMode == VIDEO_SCANMODE_PROGRESSIVE)
        return true;
    videoDeviceInfo device = {0};
    if (videoGetDeviceInfo(VIDEO_PRIMARY, 0, &device) || !device.availableModeCount)
        return true;
    for (unsigned i = 0; i < device.availableModeCount && i < sizeof(device.availableModes) / sizeof(*device.availableModes); ++i) {
        if (device.availableModes[i].resolution == VIDEO_RESOLUTION_1080 &&
            device.availableModes[i].scanMode == VIDEO_SCANMODE_PROGRESSIVE)
            return true;
    }
    return false;
}

bool uiInit(int language, bool prefer720p)
{
    locale = localeForSystemLanguage(language);
    printf("PS3NetSrv UI: locale=%s system=%d\n", locale->tag, language);
    hostMemory = memalign(HOST_BYTES, HOST_BYTES);
    if (!hostMemory || rsxInit(&context, COMMAND_BYTES, HOST_BYTES, hostMemory))
        return false;
    videoState state;
    videoResolution resolution;
    if (videoGetState(VIDEO_PRIMARY, 0, &state))
        return false;
    unsigned mode = state.displayMode.resolution;
    unsigned aspect = state.displayMode.aspect;
    unsigned preferredMode = prefer720p ? VIDEO_RESOLUTION_720 : VIDEO_RESOLUTION_1080;
    int supported = videoGetResolutionAvailability(VIDEO_PRIMARY, preferredMode, VIDEO_ASPECT_16_9, 0);
    if (supported > 0 && (prefer720p || supports1080p(&state.displayMode))) {
        mode = preferredMode;
        aspect = VIDEO_ASPECT_16_9;
    }
    if (videoGetResolution(mode, &resolution))
        return false;
    width = resolution.width;
    height = resolution.height;
    pitch = (width * sizeof(Color) + 63u) & ~63u;
    sx = (float) width / BASE_WIDTH;
    sy = (float) height / BASE_HEIGHT;
    textScale = sx < sy ? sx : sy;
    unsigned canvasBytes = (width * height * sizeof(*canvas) + HOST_BYTES - 1u) & ~(HOST_BYTES - 1u);
    canvas = memalign(HOST_BYTES, canvasBytes);
    if (!canvas || gcmMapMainMemory(canvas, canvasBytes, &canvasOffset))
        return false;
    canvasMapped = true;
    videoConfiguration configuration = {0};
    configuration.resolution = mode;
    configuration.format = VIDEO_BUFFER_FORMAT_XRGB;
    configuration.pitch = pitch;
    configuration.aspect = aspect;
    int error = videoConfigure(VIDEO_PRIMARY, &configuration, NULL, 0);
    if (error) {
        printf("PS3NetSrv video: videoConfigure failed (0x%08x)\n", (unsigned) error);
        return false;
    }
    printf("PS3NetSrv video: %ux%u requested mode=%u pitch=%u\n", width, height, mode, pitch);
    gcmSetFlipMode(GCM_FLIP_VSYNC);
    uploadDone = gcmGetLabelAddress(UPLOAD_LABEL);
    if (!uploadDone)
        return false;
    *uploadDone = 1;
    for (unsigned i = 0; i < 2; ++i) {
        buffers[i] = rsxMemalign(64, pitch * height);
        if (!buffers[i] || rsxAddressToOffset(buffers[i], &bufferOffsets[i]) ||
            gcmSetDisplayBuffer(i, bufferOffsets[i], pitch, width, height))
            return false;
        clearBuffer(bufferOffsets[i]);
    }
    /* Buffer zero may initially be the scanout target. */
    nextBuffer = 1;
    return waitForRsx();
}

static bool readyForFrame(void)
{
    return *uploadDone == 1 && (!flipPending || gcmGetFlipStatus() == 0);
}

bool uiPresent(void)
{
    if (!readyForFrame())
        return false;
    if (needsUpload[nextBuffer]) {
        unsigned rowBytes = width * sizeof(*canvas);
        *uploadDone = 0;
        /* Issue the DMA directly. The SDK's bulk helper mishandles signed pitch limits. */
        rsxSetTransferDataMode(context, GCM_TRANSFER_MAIN_TO_LOCAL);
        rsxSetTransferDataFormat(context, rowBytes, pitch, rowBytes, height, 1, 1);
        rsxSetTransferDataOffset(context, bufferOffsets[nextBuffer], canvasOffset);
        rsxSetWriteBackendLabel(context, UPLOAD_LABEL, 1);
    }
    rsxFlushBuffer(context);
    gcmResetFlipStatus();
    if (gcmSetFlip(context, nextBuffer)) {
        flipPending = false;
        return false;
    }
    rsxFlushBuffer(context);
    gcmSetWaitFlip(context);
    flipPending = true;
    needsUpload[nextBuffer] = false;
    nextBuffer ^= 1u;
    return true;
}

bool uiDraw(const BenchReport *report, BenchMode mode, unsigned seconds, bool details, bool stopping, bool stalled)
{
    if (!readyForFrame())
        return false;
    rectangle(0, 0, BASE_WIDTH, BASE_HEIGHT, BACKGROUND);
    header(report, mode, seconds, stopping, stalled);
    if (details) {
        summary(report, mode);
    } else {
        graph(report, seconds, stalled);
        statistics(report);
        comparison(report);
    }
    footer(report, details);
    const unsigned char *pixels = (const unsigned char *) canvas;
    /* Make CPU writes visible to the RSX before it reads the mapped canvas. */
    for (unsigned i = 0; i < width * height * sizeof(*canvas); i += CACHE_LINE_BYTES)
        __asm__ volatile ("dcbf 0,%0" :: "r"(pixels + i) : "memory");
    __asm__ volatile ("sync" ::: "memory");
    needsUpload[0] = needsUpload[1] = true;
    return uiPresent();
}

bool uiWaitFirstFrame(void)
{
    for (unsigned poll = 0; flipPending && poll < STARTUP_POLLS; ++poll) {
        if (readyForFrame()) {
            uint8_t displayed = 0;
            int result = gcmGetCurrentDisplayBufferId(&displayed);
            if (result == 0 && displayed < 2) {
                unsigned different = 0;
                const volatile Color *front = buffers[displayed];
                for (unsigned i = 0; i < width * height; i += 8191)
                    different += front[i / width * (pitch / sizeof(Color)) + i % width] != canvas[i];
                printf("PS3NetSrv video: displayed buffer=%u, mismatched samples=%u\n", displayed, different);
            }
            videoState status = {0};
            int error;
            for (unsigned attempt = 0; attempt < 120; ++attempt) {
                error = videoGetState(VIDEO_PRIMARY, 0, &status);
                if (error || status.state == OUTPUT_STATE_ENABLED)
                    break;
                sysUsleep(16000);
            }
            videoDeviceInfo device = {0};
            int deviceError = videoGetDeviceInfo(VIDEO_PRIMARY, 0, &device);
            printf("PS3NetSrv video: first flip complete, output state=%u mode=%u scan=%u port=0x%02x device state=%u"
                   " errors=0x%08x/0x%08x\n",
                   status.state, status.displayMode.resolution, status.displayMode.scanMode, device.portType, device.state,
                   (unsigned) error, (unsigned) deviceError);
            fflush(stdout);
            return true;
        }
        sysUsleep(1000);
    }
    return false;
}

void uiClose(void)
{
    /* Keep the mapping alive if the RSX is still using it at process exit. */
    if (!canvasMapped || (waitForRsx() && gcmUnmapEaIoAddress(canvas) == 0))
        free(canvas);
}
