#!/usr/bin/env python3
"""UV-K10 Pro: write the firmware assets (fonts, menu texts) over USB.

  python3 tools/k10_assets.py PORT info
  python3 tools/k10_assets.py PORT write build/K10/f4hwn.k10.assets.bin

The radio must run normally (not the flash mode) the firmware the pack was built
with: the pack carries its build id and any other firmware refuses it. The header
goes last, so an interrupted write never validates."""
import binascii, struct, sys, time
import serial

KEY = bytes.fromhex('166c14e62e910d402135d5401303e980')
ERR = {0: 'OK'}
RUNNING = 0xFF


def crc16(d):
    return binascii.crc_hqx(d, 0)


def xor(b):
    return bytes(x ^ KEY[i % 16] for i, x in enumerate(b))


class Radio:
    def __init__(self, port):
        self.s = serial.Serial(port, 38400, timeout=0.05)
        self.buf = bytearray()
        self.ts = int(time.time()) & 0xFFFFFFFF

    def cmd(self, no, data, timeout=5.0):
        p = struct.pack('<HH', no, len(data)) + data
        p += b'\0' * (len(p) % 2)
        self.s.write(b'\xab\xcd' + struct.pack('<H', len(p)) + xor(p + struct.pack('<H', crc16(p))) + b'\xdc\xba')
        t0 = time.time()
        while time.time() - t0 < timeout:
            self.buf += self.s.read(512)
            while (i := self.buf.find(b'\xab\xcd')) >= 0 and len(self.buf) >= i + 4:
                n = struct.unpack_from('<H', self.buf, i + 2)[0]
                if len(self.buf) < i + 8 + n:
                    break
                r = xor(bytes(self.buf[i + 4:i + 4 + n]))
                del self.buf[:i + 8 + n]
                if len(r) >= 4 and struct.unpack_from('<H', r)[0] == no + 1:
                    return r[4:]
        raise TimeoutError(f'no answer to 0x{no:04X}')


def check(r, what):
    if r[1]:
        sys.exit(f'{what} failed, code {r[1]}')


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    q = Radio(sys.argv[1])
    print('firmware', q.cmd(0x0514, struct.pack('<I', q.ts))[:16].split(b'\0')[0].decode(errors='replace'))
    r = q.cmd(0x0750, bytes([RUNNING, 0]))
    build = r[4 + 32:4 + 32 + 16]
    print(f'slot {r[0]}, zone status {r[1]}, fonts loaded: {bool(r[3])}, build id {build.hex()}')
    if sys.argv[2] == 'info':
        return
    pack = open(sys.argv[3], 'rb').read()
    magic, ver, hs, size, crc = struct.unpack_from('<4sHHII', pack)
    if magic != b'FWA1' or hs != 32 or size != len(pack) - 32 or crc != binascii.crc32(pack[32:]):
        sys.exit('not a complete asset pack')
    if pack[16:32] != build:
        sys.exit('this pack belongs to another build of the firmware')
    check(q.cmd(0x0752, bytes([RUNNING, 0]) + struct.pack('<I', q.ts)), 'erase')
    # A full-speed USB CDC OUT frame whose length is exactly a multiple
    # of 64 may remain buffered until a short packet arrives. The command
    # framing adds 24 bytes (including padding for an odd payload length).
    # Avoid such lengths, including the final short payload fragment.
    order = []
    off = hs
    while off < len(pack):
        n = min(128, len(pack) - off)
        if (24 + ((n + 1) & ~1)) % 64 == 0:
            n -= 8
        order.append((off, pack[off:off+n]))
        off += n
    order.append((0, pack[:hs]))  # publish the valid header last
    for k, (off, chunk) in enumerate(order):
        check(q.cmd(0x0754, bytes([RUNNING, 0]) + struct.pack('<IHI', off, len(chunk), q.ts) + chunk), f'write at 0x{off:X}')
        print(f'\r{k + 1}/{len(order)}', end='', flush=True)
    print()
    check(q.cmd(0x0756, bytes([RUNNING, 0])), 'check')
    print('written and loaded')


if __name__ == '__main__':
    main()
