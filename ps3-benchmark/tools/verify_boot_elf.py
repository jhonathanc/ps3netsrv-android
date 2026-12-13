#!/usr/bin/env python3
"""Verify the PSL1GHT PPU process parameters before wrapping an ELF as a SELF."""

import struct
import sys
from pathlib import Path


PT_PS3_PROCESS_PARAM = 0x60000001
PROCESS_PARAM_MAGIC = 0x13BCC5F6


def verify(path):
    elf = path.read_bytes()
    if elf[:7] != b"\x7fELF\x02\x02\x01" or struct.unpack_from(">H", elf, 18)[0] != 21:
        raise ValueError("expected a big-endian PowerPC64 ELF")
    program_headers, = struct.unpack_from(">Q", elf, 32)
    entry_size, count = struct.unpack_from(">HH", elf, 54)
    for index in range(count):
        kind, _, offset, _, _, size, _, _ = struct.unpack_from(
            ">IIQQQQQQ", elf, program_headers + index * entry_size
        )
        if kind == PT_PS3_PROCESS_PARAM and size >= 32:
            declared_size, magic, _, _, priority, stack_size = struct.unpack_from(">6I", elf, offset)
            if 32 <= declared_size <= size and magic == PROCESS_PARAM_MAGIC and priority and stack_size:
                return
    raise ValueError("missing or invalid PS3 process parameters (SYS_PROCESS_PARAM)")


if __name__ == "__main__":
    path = Path(sys.argv[1])
    try:
        verify(path)
    except (OSError, ValueError, struct.error) as error:
        sys.exit(f"{path}: {error}")
