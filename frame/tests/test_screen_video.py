"""Framing, lock gating and private frame publication."""
import struct
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/'desktop'))
from phone_link import PhoneLink
from screen_video import ScreenFrames, dimensions, read_packet, MAX_PACKET


class ScreenTests(unittest.TestCase):
    def test_scrcpy_framing(self):
        source = Mock()
        source.recv.side_effect = [struct.pack('!4sII', b'h264', 640, 1280),
                                   struct.pack('!QI', 1 << 63, 3), b'abc',
                                   struct.pack('!QI', 0, MAX_PACKET+1)]
        self.assertEqual(dimensions(source), (640, 1280))
        self.assertEqual(read_packet(source), (True, b'abc'))
        with self.assertRaises(ValueError):
            read_packet(source)

    def test_requires_recent_unlock_and_headset_presence(self):
        link = PhoneLink(None, None)
        now = time.monotonic_ns()
        link.headset_presence(True, now)
        self.assertFalse(link.can_mirror())
        link.unlocked_at = now
        self.assertTrue(link.can_mirror())
        link.headset_presence(False, now)
        self.assertFalse(link.can_mirror())
        link.headset_presence(True, now)
        link.unlocked_at -= 1_000_000_000
        self.assertFalse(link.can_mirror())

    def test_private_ram_frame_epoch_and_cleanup(self):
        with tempfile.TemporaryDirectory() as folder:
            metadata=Path(folder)/'screen.json'
            frames=ScreenFrames(metadata)
            path=frames.path
            try:
                self.assertEqual(path.stat().st_mode & 0o777,0o600)
                self.assertEqual(path.parent.stat().st_mode & 0o777,0o700)
                frames.publish(bytes([12,34,56,255])*16*32,16,32)
                magic,w,h,seq,stamp,size,active=struct.unpack_from('<8sIIQQII',frames.memory)
                self.assertEqual((magic,w,h,seq,size,active),(b'FPSCRN01',16,32,1,2048,1))
                self.assertGreater(stamp,0)
                time.sleep(.002); frames.keep_alive()
                self.assertGreater(struct.unpack_from('<Q',frames.memory,24)[0],stamp)
                epoch=struct.unpack_from('<Q',frames.memory,40)[0]
                frames.clear()
                frames.keep_alive()
                self.assertEqual(struct.unpack_from('<I',frames.memory,36)[0],0)
                self.assertGreater(struct.unpack_from('<Q',frames.memory,40)[0],epoch)
                with self.assertRaises(ValueError):frames.publish(b'short',16,32)
            finally: frames.close()
            self.assertFalse(path.exists())
            self.assertFalse(metadata.exists())


if __name__ == '__main__':
    unittest.main()
