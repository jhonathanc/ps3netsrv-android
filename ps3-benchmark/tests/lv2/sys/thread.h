#ifndef TEST_LV2_THREAD_H
#define TEST_LV2_THREAD_H

#include <pthread.h>
#include <stddef.h>
#include <stdint.h>

#define THREAD_JOINABLE 1

typedef pthread_t sys_ppu_thread_t;

int sysThreadCreate(sys_ppu_thread_t *id, void (*entry)(void *), void *arg, uint64_t priority,
                    size_t stack, uint64_t flags, const char *name);
int sysThreadJoin(sys_ppu_thread_t id, uint64_t *value);
int sysThreadYield(void);
_Noreturn void sysThreadExit(uint64_t status);

#endif
