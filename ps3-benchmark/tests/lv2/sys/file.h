#ifndef TEST_LV2_FILE_H
#define TEST_LV2_FILE_H

#include <stdint.h>

#define SYS_O_RDONLY 0

typedef struct {
    uint64_t st_size;
} sysFSStat;

int sysLv2FsOpen(const char *path, int flags, int *fd, unsigned mode, const void *arg, uint64_t length);
int sysLv2FsFStat(int fd, sysFSStat *info);
int sysLv2FsRead(int fd, void *buffer, uint64_t length, uint64_t *received);
int sysLv2FsLSeek64(int fd, uint64_t position, int direction, uint64_t *actual);
int sysLv2FsClose(int fd);

#endif
