#include "worker.h"

#include <sys/systime.h>

static uint64_t timebaseHz, timebaseOrigin;

static uint64_t ticks(void)
{
    uint64_t value;
    __asm__ volatile ("mftb %0" : "=r"(value));
    return value;
}

void workerInit(void)
{
    timebaseHz = sysGetTimebaseFrequency();
    timebaseOrigin = ticks();
    if (!timebaseHz)
        timebaseHz = 79800000u;
}

uint64_t clockUs(void)
{
    uint64_t now = ticks() - timebaseOrigin;
    return (now / timebaseHz) * SECOND_US + (now % timebaseHz) * SECOND_US / timebaseHz;
}
