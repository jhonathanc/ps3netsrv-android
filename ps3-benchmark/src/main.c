#include "ui.h"
#include "worker.h"

#include <inttypes.h>
#include <stdio.h>
#include <string.h>

#include <io/pad.h>
#include <sys/process.h>
#include <sys/systime.h>
#include <sysutil/sysutil.h>

SYS_PROCESS_PARAM(1001, 0x100000);

enum {
    CROSS = 1u << 0, CIRCLE = 1u << 1, SQUARE = 1u << 2, TRIANGLE = 1u << 3,
    LEFT = 1u << 4, RIGHT = 1u << 5, RESTART = 1u << 6
};

typedef struct {
    bool quit, menu;
} SystemEvents;

static void systemEvent(uint64_t event, uint64_t parameter, void *data)
{
    (void) parameter;
    SystemEvents *events = data;
    if (event == SYSUTIL_EXIT_GAME)
        events->quit = true;
    if (event == SYSUTIL_MENU_OPEN)
        events->menu = true;
    if (event == SYSUTIL_MENU_CLOSE)
        events->menu = false;
}

static unsigned readPad(void)
{
    static unsigned current[MAX_PADS];
    padInfo pads = {0};
    unsigned pressed = 0;
    if (ioPadGetInfo(&pads) != 0)
        return 0;
    for (unsigned i = 0; i < MAX_PADS; ++i) {
        if (!pads.status[i]) {
            current[i] = 0;
            continue;
        }
        padData data = {0};
        if (ioPadGetData(i, &data) != 0 || data.len == 0)
            continue;
        unsigned buttons = (data.BTN_CROSS ? CROSS : 0) | (data.BTN_CIRCLE ? CIRCLE : 0)
                         | (data.BTN_SQUARE ? SQUARE : 0) | (data.BTN_TRIANGLE ? TRIANGLE : 0)
                         | (data.BTN_LEFT ? LEFT : 0) | (data.BTN_RIGHT ? RIGHT : 0)
                         | (data.BTN_R1 ? RESTART : 0);
        pressed |= buttons & ~current[i];
        current[i] = buttons;
    }
    return pressed;
}

int main(int argc, char *argv[])
{
    bool autorun = false, prefer720p = false;
    for (int i = 1; i < argc; ++i) {
        autorun |= strcmp(argv[i], "--autorun") == 0;
        prefer720p |= strcmp(argv[i], "--720p") == 0;
    }
    printf("PS3NetSrv Network Benchmark: startup, autorun=%d\n", autorun);
    fflush(stdout);
    workerInit();
    int language = SYSUTIL_LANG_ENGLISH_US;
    if (sysUtilGetSystemParamInt(SYSUTIL_SYSTEMPARAM_ID_LANG, &language) != 0)
        language = SYSUTIL_LANG_ENGLISH_US;
    if (!uiInit(language, prefer720p)) {
        puts("PS3NetSrv Network Benchmark: RSX display initialization failed");
        uiClose();
        return 1;
    }
    puts("PS3NetSrv Network Benchmark: RSX display initialized");
    fflush(stdout);
    if (ioPadInit(MAX_PADS) != 0) {
        uiClose();
        return 1;
    }
    SystemEvents events = {0};
    sysUtilRegisterCallback(SYSUTIL_EVENT_SLOT0, systemEvent, &events);
    BenchMode selectedMode = MODE_SEQUENTIAL, runningMode = MODE_SEQUENTIAL;
    unsigned duration = autorun ? 0 : 1, runningDuration = duration, revision = 0;
    uint64_t lastPublish = clockUs();
    bool details = false, stopping = false, restarting = false, redraw = true, lastStalled = false;
    BenchReport report = { .state = BENCH_IDLE };
    BenchReport ready = { .state = BENCH_IDLE };
    /* Present the dashboard before the first system-menu callback can pause redraws. */
    if (!uiDraw(&ready, selectedMode, durations[duration], false, false, false) ||
        !uiWaitFirstFrame()) {
        puts("PS3NetSrv video: no first frame presented");
        fflush(stdout);
        sysUtilUnregisterCallback(SYSUTIL_EVENT_SLOT0);
        ioPadEnd();
        uiClose();
        return 1;
    }
    redraw = false;
    if (autorun)
        workerStart(selectedMode, durations[duration]);
    while (!events.quit) {
        sysUtilCheckCallback();
        unsigned pressed = readPad();
        if (events.menu) {
            uiPresent();
            sysUsleep(16000);
            continue;
        }
        if (pressed & CIRCLE)
            break;
        BenchState previousState = report.state;
        uint64_t previousSecond = report.elapsedUs / SECOND_US;
        if (workerSnapshot(&report, &revision)) {
            lastPublish = clockUs();
            if (report.state != previousState) {
                if (report.state == BENCH_COMPLETE || report.state == BENCH_STOPPED || report.state == BENCH_ERROR)
                    details = !restarting;
                redraw = true;
            }
            redraw |= report.elapsedUs / SECOND_US != previousSecond;
        }
        if (pressed & TRIANGLE)
            details = !details;
        bool active = workerActive();
        if (active) {
            if ((pressed & CROSS) || (pressed & RESTART)) {
                restarting = (pressed & RESTART) != 0;
                stopping = true;
                workerStop();
            }
        } else {
            if (pressed & SQUARE) {
                selectedMode = (selectedMode + 1u) % MODE_COUNT;
                details = false;
            }
            if (pressed & (LEFT | RIGHT)) {
                duration = (duration + ((pressed & RIGHT) ? 1 : durationCount - 1)) % durationCount;
                details = false;
            }
            if ((pressed & (CROSS | RESTART)) || restarting) {
                runningMode = selectedMode;
                runningDuration = duration;
                workerStart(runningMode, durations[runningDuration]);
                report = (BenchReport) { .state = BENCH_OPENING };
                lastPublish = clockUs();
                details = false;
                restarting = false;
            } else {
                workerJoin();
            }
            redraw |= stopping;
            stopping = false;
        }
        bool stalled = active && report.state == BENCH_RUNNING && clockUs() - lastPublish >= SECOND_US;
        redraw |= pressed != 0 || stalled != lastStalled;
        lastStalled = stalled;
        if (redraw) {
            bool matching = runningMode == selectedMode && runningDuration == duration;
            const BenchReport *display = details || matching ? &report : &ready;
            BenchMode mode = details ? runningMode : selectedMode;
            unsigned seconds = durations[details ? runningDuration : duration];
            redraw = !uiDraw(display, mode, seconds, details, stopping, stalled);
        } else {
            uiPresent();
        }
        sysUsleep(16000);
    }
    workerStop();
    workerJoin();
    sysUtilUnregisterCallback(SYSUTIL_EVENT_SLOT0);
    ioPadEnd();
    uiClose();
    return 0;
}
