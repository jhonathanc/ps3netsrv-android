#ifndef BENCHMARK_UI_H
#define BENCHMARK_UI_H

#include "benchmark.h"

bool uiInit(int language, bool prefer720p);
void uiClose(void);
bool uiDraw(const BenchReport *report, BenchMode mode, unsigned seconds, bool details,
            bool stopping, bool stalled);
bool uiPresent(void);
bool uiWaitFirstFrame(void);

#endif
