#!/usr/bin/env python3
"""Inspect a live benchmark disc and optionally time sequential NETISO reads."""

import argparse
import hashlib
import io
import socket
import struct
import time
from pathlib import Path


DISC = "PS3NetSrv Network Benchmark.iso"
DISC_PATH = f"/PS3ISO/{DISC}"
BLOCK = 2048
TRANSFER_BLOCK = 1024 * 1024
DATA_BYTES = 3 * 1024 ** 3
DATA_PATH = "/PS3_GAME/USRDIR/DATA"


def receive_into(sock, buffer):
    view = memoryview(buffer)
    while view:
        count = sock.recv_into(view)
        if count == 0:
            raise EOFError("Incomplete NETISO response")
        view = view[count:]


def receive(sock, size):
    buffer = bytearray(size)
    receive_into(sock, buffer)
    return bytes(buffer)


def path_command(sock, opcode, path):
    name = path.encode("utf-8")
    sock.sendall(struct.pack(">HH12x", opcode, len(name)) + name)


def listing_size(sock):
    path_command(sock, 0x122A, "/PS3ISO")
    status, = struct.unpack(">i", receive(sock, 4))
    if status == -1:
        return None
    if status != 0:
        raise OSError(f"Unexpected OPEN_DIR response {status}")
    sock.sendall(struct.pack(">H14x", 0x1232))
    count, = struct.unpack(">q", receive(sock, 8))
    if not 0 <= count <= 4096:
        raise OSError(f"Unexpected READ_DIR count {count}")
    found = None
    for _ in range(count):
        size, _, directory, name = struct.unpack(">qqB512s", receive(sock, 529))
        if name.split(b"\0", 1)[0] == DISC.encode("utf-8") and not directory:
            found = size
    return found


class NetIsoImage(io.RawIOBase):
    def __init__(self, sock):
        self.sock = sock
        path_command(sock, 0x1224, DISC_PATH)
        self.size, _ = struct.unpack(">qq", receive(sock, 16))
        if self.size <= 0:
            raise OSError(f"Cannot open {DISC_PATH}")
        self.position = 0

    def readable(self):
        return True

    def seekable(self):
        return True

    def tell(self):
        return self.position

    def seek(self, offset, whence=io.SEEK_SET):
        base = {io.SEEK_SET: 0, io.SEEK_CUR: self.position, io.SEEK_END: self.size}[whence]
        if base + offset < 0:
            raise ValueError("Negative disc offset")
        self.position = base + offset
        return self.position

    def readinto(self, buffer):
        length = min(len(buffer), TRANSFER_BLOCK, self.size - self.position)
        if length <= 0:
            return 0
        self.sock.sendall(struct.pack(">H2xIQ", 0x1227, length, self.position))
        received, = struct.unpack(">i", receive(self.sock, 4))
        if not 0 < received <= length:
            raise OSError(f"Unexpected READ_FILE length {received} at {self.position}")
        receive_into(self.sock, memoryview(buffer)[:received])
        self.position += received
        return received

    def critical_read(self, offset, buffer):
        self.sock.sendall(struct.pack(">H2xIQ", 0x1225, len(buffer), offset))
        receive_into(self.sock, buffer)


def require(condition, explanation):
    if not condition:
        raise ValueError(explanation)


def inspect(image, bundle):
    import pycdlib

    iso = pycdlib.PyCdlib()
    with io.BufferedReader(image) as stream:
        iso.open_fp(stream)
        require(iso.has_joliet(), "Missing Joliet descriptor")
        for path, magic in (
            ("/PS3_DISC.SFB", b".SFB"),
            ("/PS3_GAME/PARAM.SFO", b"\x00PSF"),
            ("/PS3_GAME/ICON0.PNG", b"\x89PNG\r\n\x1a\n"),
            ("/PS3_GAME/USRDIR/EBOOT.BIN", b"SCE\0"),
        ):
            record = iso.get_record(iso_path=f"{path};1")
            require(record.get_data_length() <= 8 * 1024 * 1024, f"Unexpected size for {path}")
            payload = io.BytesIO()
            iso.get_file_from_iso_fp(payload, iso_path=f"{path};1")
            data = payload.getvalue()
            require(data.startswith(magic), f"Invalid header for {path}")
            if bundle:
                require(data == (bundle / path[1:]).read_bytes(), f"Payload differs for {path}")
            print(f"{path}  {len(data):,} bytes  SHA-256 {hashlib.sha256(data).hexdigest()}")

        extents = []
        for index in range(8):
            path = f"{DATA_PATH}/BENCHMARK_{index:02d}.DAT"
            record = iso.get_record(iso_path=f"{path};1")
            require(record.get_data_length() == DATA_BYTES, f"Unexpected extent size for {path}")
            offset = BLOCK * record.extent_location()
            require(offset + DATA_BYTES <= image.size, f"Extent outside disc for {path}")
            extents.append(offset)
        iso.close()

        require(extents[-1] > 2**32, "Expected synthetic regions above 4 GiB")
        require(all(right - left == DATA_BYTES for left, right in zip(extents, extents[1:])),
                "Synthetic extents are not contiguous")
        for relative in (4 * TRANSFER_BLOCK - 67, DATA_BYTES - 53, DATA_BYTES * 2 + 111):
            position = extents[0] + relative
            stream.seek(position)
            normal = stream.read(317)
            critical = bytearray(len(normal))
            image.critical_read(position, critical)
            require(len(normal) == 317 and len(set(normal)) > 64 and normal == critical,
                    f"Unexpected data from critical read at {position}")
        stream.seek(-1, io.SEEK_END)
        require(len(stream.read(2)) == 1 and not stream.read(1), "Unexpected EOF behavior")

    print(f"ISO 9660 and Joliet parsed. Eight 3 GiB extents in {image.size:,} virtual bytes.")
    return extents[0], extents[-1] + DATA_BYTES


def measure(image, start, end, seconds):
    payload = bytearray(TRANSFER_BLOCK)
    position = start
    size = 0
    begun = time.monotonic()
    elapsed = 0.0
    while elapsed < seconds:
        image.critical_read(position, payload)
        position += len(payload)
        size += len(payload)
        if position == end:
            position = start
        elapsed = time.monotonic() - begun
    mbps = size * 8 / elapsed / 1_000_000
    print(f"NETISO client: {size:,} bytes in {elapsed:.3f} s, {mbps:.2f} Mbps / {mbps / 8:.2f} MB/s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host")
    parser.add_argument("--port", type=int, default=38008)
    parser.add_argument("--bundle", type=Path, help="compare small disc files with this local directory")
    parser.add_argument("--seconds", type=int, choices=range(61), default=0, metavar="0..60")
    parser.add_argument("--expect-hidden", action="store_true", help="verify the disabled disc is absent")
    args = parser.parse_args()
    address = (args.host, args.port)
    with socket.create_connection(address, timeout=10) as sock:
        size = listing_size(sock)
    if args.expect_hidden:
        require(size is None, "Benchmark is still listed")
        with socket.create_connection(address, timeout=10) as sock:
            path_command(sock, 0x1224, DISC_PATH)
            require(struct.unpack(">q", receive(sock, 8))[0] == -1, "Disabled disc still opens")
        print("Disabled benchmark is absent from listings and cannot be opened.")
        return
    require(size is not None, f"{DISC} is absent from /PS3ISO")
    with socket.create_connection(address, timeout=10) as sock:
        image = NetIsoImage(sock)
        require(image.size == size, "Directory size differs from OPEN_FILE size")
        start, end = inspect(image, args.bundle)
    if args.seconds:
        with socket.create_connection(address, timeout=10) as sock:
            measure(NetIsoImage(sock), start, end, args.seconds)


if __name__ == "__main__":
    main()
