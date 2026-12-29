"""BLE wire and trust boundary; no D-Bus, GUI or radio dependencies."""
import struct
import time

SERVICE = 'f7a10001-81a6-4c44-9c79-99ac54174901'
CONTROL = 'f7a10002-81a6-4c44-9c79-99ac54174901'


class ControlFragments:
    """One bounded control message per device; partial messages expire."""
    def __init__(self):
        self.pending = {}

    def receive(self, device, value, now=None):
        now = time.monotonic() if now is None else now
        self.pending = {k: v for k, v in self.pending.items() if now-v[0] < 3}
        if len(value) < 6:
            raise ValueError('Invalid Bluetooth control fragment')
        ident, offset, total = struct.unpack_from('<HHH', value)
        if not 0 < total <= 32768 or offset+len(value)-6 > total:
            raise ValueError('Bluetooth control size exceeds limit')
        if offset == 0:
            if device not in self.pending and len(self.pending) >= 4:
                raise ValueError('Too many Bluetooth control clients')
            self.pending[device] = (now, ident, total, bytearray())
        entry = self.pending.get(device)
        if not entry or entry[1:3] != (ident, total) or len(entry[3]) != offset:
            raise ValueError('Out-of-order Bluetooth control fragment')
        entry[3].extend(value[6:])
        if len(entry[3]) != total:
            self.pending[device] = (now, ident, total, entry[3])
            return None
        del self.pending[device]
        return bytes(entry[3])
