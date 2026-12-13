#include "worker.h"

#include <assert.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include <sys/file.h>
#include <sys/systime.h>
#include <sys/thread.h>

typedef enum { NORMAL, MISSING_DISC_FILE, SHORT_READ, INTERRUPTED } Scenario;
static atomic_uint_fast64_t currentTime;
static atomic_bool waitingForRead, allowRead;
static Scenario scenario;
static uint64_t positions[DISC_FILES];
static unsigned opens, closes;
static void (*entryPoint)(void *);
static void *entryArg;

uint64_t clockUs(void)
{
    return atomic_load(&currentTime);
}

int sysUsleep(unsigned microseconds)
{
    atomic_fetch_add(&currentTime, microseconds);
    return 0;
}

int sysLv2FsOpen(const char *path, int flags, int *fd, unsigned mode, const void *arg, uint64_t length)
{
    (void) mode;
    (void) arg;
    (void) length;
    unsigned index;
    char trailing;
    assert(flags == SYS_O_RDONLY);
    assert(sscanf(path, "/dev_bdvd/PS3_GAME/USRDIR/DATA/BENCHMARK_%2u.DAT%c", &index, &trailing) == 1);
    assert(index < DISC_FILES);
    if (scenario == MISSING_DISC_FILE && index == 3)
        return -42;
    *fd = index;
    positions[index] = 0;
    ++opens;
    return 0;
}

int sysLv2FsFStat(int fd, sysFSStat *info)
{
    assert(fd >= 0 && fd < DISC_FILES);
    info->st_size = DISC_FILE_BYTES;
    return 0;
}

int sysLv2FsRead(int fd, void *buffer, uint64_t length, uint64_t *received)
{
    assert(fd >= 0 && fd < DISC_FILES && buffer != NULL);
    assert(positions[fd] + length <= DISC_FILE_BYTES);
    bool warmed = clockUs() >= WARMUP_US;
    if (warmed && scenario == INTERRUPTED) {
        atomic_store(&waitingForRead, true);
        while (!atomic_load(&allowRead))
            sysThreadYield();
    }
    *received = warmed && scenario == SHORT_READ ? length / 2 : length;
    positions[fd] += *received;
    atomic_fetch_add(&currentTime, SECOND_US / 4);
    return 0;
}

int sysLv2FsLSeek64(int fd, uint64_t position, int direction, uint64_t *actual)
{
    assert(fd >= 0 && fd < DISC_FILES && position < DISC_FILE_BYTES && direction == SEEK_SET);
    positions[fd] = position;
    *actual = position;
    return 0;
}

int sysLv2FsClose(int fd)
{
    assert(fd >= 0 && fd < DISC_FILES);
    ++closes;
    return 0;
}

static void *threadEntry(void *unused)
{
    (void) unused;
    entryPoint(entryArg);
    return NULL;
}

int sysThreadCreate(sys_ppu_thread_t *id, void (*entry)(void *), void *arg, uint64_t priority,
                    size_t stack, uint64_t flags, const char *name)
{
    (void) priority;
    (void) stack;
    (void) flags;
    (void) name;
    entryPoint = entry;
    entryArg = arg;
    return pthread_create(id, NULL, threadEntry, NULL);
}

int sysThreadJoin(sys_ppu_thread_t id, uint64_t *value)
{
    *value = 0;
    return pthread_join(id, NULL);
}

int sysThreadYield(void)
{
    struct timespec delay = { .tv_nsec = 100000 };
    return nanosleep(&delay, NULL);
}

_Noreturn void sysThreadExit(uint64_t status)
{
    (void) status;
    pthread_exit(NULL);
}

static void reset(Scenario next)
{
    atomic_store(&currentTime, 0);
    atomic_store(&waitingForRead, false);
    atomic_store(&allowRead, false);
    opens = closes = 0;
    scenario = next;
}

static BenchReport result(void)
{
    for (unsigned i = 0; i < 5000 && workerActive(); ++i)
        sysThreadYield();
    assert(!workerActive());
    workerJoin();
    BenchReport report = {0};
    unsigned revision = 0;
    assert(workerSnapshot(&report, &revision));
    return report;
}

int main(void)
{
    reset(MISSING_DISC_FILE);
    workerStart(MODE_SEQUENTIAL, 30);
    BenchReport report = result();
    assert(report.state == BENCH_ERROR && report.operations == 0 && report.lastError == -42);
    assert(opens == 3 && closes == 3);

    reset(SHORT_READ);
    workerStart(MODE_SEQUENTIAL, 30);
    report = result();
    assert(report.state == BENCH_ERROR && report.operations == 3 && report.errors == 3);
    assert(report.bytes == 3u * (1u << 19) && report.warmupErrors == 0);
    assert(opens == DISC_FILES && closes == DISC_FILES);

    reset(INTERRUPTED);
    workerStart(MODE_SEQUENTIAL, 0);
    for (unsigned i = 0; i < 5000 && !atomic_load(&waitingForRead); ++i)
        sysThreadYield();
    assert(atomic_load(&waitingForRead) && workerActive());
    workerStop();
    assert(workerActive());
    atomic_store(&allowRead, true);
    report = result();
    assert(report.state == BENCH_STOPPED && report.operations == 1 && report.bytes == (1u << 20));
    assert(report.errors == 0 && closes == DISC_FILES);

    reset(NORMAL);
    workerStart(MODE_BLOCKS, 30);
    report = result();
    assert(report.state == BENCH_COMPLETE && report.elapsedUs == 30 * SECOND_US && report.operations == 120);
    assert(report.errors == 0 && report.warmupErrors == 0 && closes == DISC_FILES);
    for (unsigned i = 0; i < BLOCK_COUNT; ++i) {
        assert(report.blockUs[i] == 5 * SECOND_US);
        assert(report.blockBytes[i] == 20 * blockSizes[i]);
    }
    puts("PS3 benchmark worker tests passed");
    return 0;
}
