"""Decode the pinned scrcpy H.264 stream into private shared memory."""
import json
import mmap
import os
from contextlib import contextmanager
from pathlib import Path
import platform
import socket
import select
import struct
import subprocess
import tempfile
import threading
import time
import fcntl

MAX_PACKET = 2 * 1024 * 1024
MAX_PIXELS = 2_000_000
HEADER = 64
MAGIC = b'FPSCRN01'
# Access-unit delimiter, primary_pic_type=7. Android delivers complete access
# units, but FFmpeg's byte-stream parser otherwise waits for the following frame
# to discover that the current one ended. A delimiter makes that boundary explicit.
ACCESS_UNIT_END = b'\x00\x00\x00\x01\x09\xf0'


def exact(source, count):
    data = bytearray()
    while len(data) < count:
        chunk = source.recv(count-len(data))
        if not chunk:
            raise ConnectionError('Video connection ended')
        data.extend(chunk)
    return bytes(data)


def read_packet(source):
    stamp, length = struct.unpack('!QI', exact(source, 12))
    if not 0 < length <= MAX_PACKET:
        raise ValueError('Invalid video packet length')
    return bool(stamp >> 63), exact(source, length)


def dimensions(sock):
    codec, w, h = struct.unpack('!4sII', exact(sock, 12))
    if codec != b'h264' or min(w, h) < 16 or max(w, h) > 1280:
        raise ValueError('Unsupported screen format')
    return w, h


class ScreenFrames:
    """One latest RGBA frame in private tmpfs; flock prevents torn ARM reads.

    Header: magic[8], LE width/height u32, sequence/time u64, length/active u32.
    The renderer takes a nonblocking shared lock and copies before releasing it.
    No screenshot data goes into the diagnostic recording directory.
    """
    def __init__(self, metadata):
        self.folder = tempfile.TemporaryDirectory(prefix='framephone-screen-', dir='/dev/shm')
        self.path = Path(self.folder.name)/'rgba'
        self.fd = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_RDWR, 0o600)
        os.ftruncate(self.fd, HEADER + MAX_PIXELS*4)
        self.memory = mmap.mmap(self.fd, 0)
        self.sequence = 0
        self.epoch = 1
        self.lock = threading.Lock()
        self.metadata = Path(metadata)
        temporary = self.metadata.with_suffix('.tmp')
        temporary.write_text(json.dumps({'schema': 'framephone-screen-v1', 'path': str(self.path)}))
        temporary.replace(self.metadata)

    @contextmanager
    def _write(self):
        # flock protects the separate renderer process; a mutex also serializes
        # our decoder/transport threads, which share one open file description.
        with self.lock:
            fcntl.flock(self.fd, fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(self.fd, fcntl.LOCK_UN)

    def publish(self, rgba, width, height):
        if len(rgba) != width*height*4 or width*height > MAX_PIXELS:
            raise ValueError('Invalid decoded frame')
        with self._write():
            self.memory[HEADER:HEADER+len(rgba)] = rgba
            self.sequence += 1
            struct.pack_into('<8sIIQQII', self.memory, 0, MAGIC, width, height,
                             self.sequence, time.monotonic_ns(), len(rgba), 1)
            struct.pack_into('<Q', self.memory, 40, self.epoch)

    def keep_alive(self):
        # A static display may emit no new encoded frames. This renews validity,
        # not capture/decode time, and can never resurrect a cleared publication.
        with self._write():
            if self.sequence and struct.unpack_from('<I', self.memory, 36)[0] == 1:
                struct.pack_into('<Q', self.memory, 24, time.monotonic_ns())

    def clear(self):
        with self._write():
            struct.pack_into('<I', self.memory, 36, 0)
            self.epoch += 1
            struct.pack_into('<Q', self.memory, 40, self.epoch)

    def close(self):
        self.clear()
        self.memory.close()
        os.close(self.fd)
        try:
            if json.loads(self.metadata.read_text()).get('path') == str(self.path):
                self.metadata.unlink(missing_ok=True)
        except (OSError, ValueError):
            pass
        self.folder.cleanup()


def decoder_base():
    override = os.environ.get('FRAMEPHONE_FFMPEG')
    if override:
        return [override], os.environ.copy(), False
    host = Path('/usr/bin/ffmpeg')
    if host.is_file():
        env = {k: v for k, v in os.environ.items() if not k.startswith(('LD_', 'PYTHON', 'TCL_', 'TK_', 'FRAMEPHONE_'))}
        return [str(host)], env, platform.machine() in ('aarch64', 'arm64')
    root = os.environ.get('FRAMEPHONE_RUNTIME_ROOT')
    if root:
        # libavdevice links PulseAudio; libpulsecommon lives below the ordinary
        # library path and its ELF RUNPATH otherwise points outside the bundle.
        extra = sorted(str(p) for p in (Path(root)/'usr/lib').glob('*-linux-gnu/pulseaudio'))
        libraries = ':'.join([os.environ['FRAMEPHONE_LIBRARY_PATH'], *extra])
        env = dict(os.environ, LD_LIBRARY_PATH=libraries)
        return [os.environ['FRAMEPHONE_LOADER'], '--library-path', libraries,
                str(Path(root)/'usr/bin/ffmpeg')], env, False
    raise OSError('FFmpeg missing; rebuild the Frame package or install ffmpeg for a development run')


class ScreenVideo:
    def __init__(self, mirror, allowed, metadata):
        self.mirror = mirror
        self.allowed = lambda: not self.stopped.is_set() and not mirror.stopped.is_set() and allowed()
        self.frames = ScreenFrames(metadata)
        self.stopped = threading.Event()
        self.sock = self.process = None
        self.status = 'Waiting for screen capture'
        self.hardware_failed = False
        self.decoded = 0
        self.streaming = False
        self.decoder_error = ''
        self.thread = threading.Thread(target=self._run, name='screen-video', daemon=True)
        self.thread.start()

    def _decode(self, sock, size):
        self.decoder_error = ''
        width, height = size
        command, env, hardware = decoder_base()
        hardware = hardware and not self.hardware_failed
        command += ['-hide_banner', '-loglevel', 'error', '-nostdin', '-filter_threads', '1', '-probesize', '32',
                    '-analyzeduration', '0', '-fpsprobesize', '0', '-flags', 'low_delay',
                    '-thread_type', 'slice', '-threads', '2', '-max_pixels', str(MAX_PIXELS)]
        # Name the software decoder explicitly: host builds can prefer a hardware
        # decoder even after our hardware attempt has failed.
        command += ['-c:v', 'h264_v4l2m2m' if hardware else 'h264']
        command += ['-f', 'h264', '-i', 'pipe:0', '-an', '-sn', '-dn']
        command += ['-vf', f'scale={width}:{height}:flags=fast_bilinear']
        # Rawvideo's frame-threaded encoder can itself queue several frames.
        # Flush each image, including a small/static image below the IO buffer size.
        command += ['-vsync', '0', '-pix_fmt', 'rgba', '-threads', '1',
                    '-flush_packets', '1', '-f', 'rawvideo', 'pipe:1']
        out_w, out_h = width, height
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                   stderr=subprocess.PIPE, env=env, bufsize=0)
        self.process = process
        self.status = 'Starting screen decoder'
        ended = threading.Event()
        began = time.monotonic()
        progress = [began]
        input_at = [0.0]
        errors = []
        count = [0]
        stalled = threading.Event()
        decoder_failed = threading.Event()
        publication = threading.Lock()

        def output():
            try:
                size = out_w*out_h*4
                report_at, report_count, fps = time.monotonic(), 0, None
                while not self.stopped.is_set() and not ended.is_set():
                    data = bytearray()
                    while len(data) < size:
                        chunk = process.stdout.read(size-len(data))
                        if not chunk:
                            return
                        data.extend(chunk)
                    with publication:
                        if self.allowed() and not ended.is_set():
                            self.frames.publish(data, out_w, out_h)
                            self.streaming = True
                    progress[0] = time.monotonic()
                    count[0] += 1
                    self.decoded += 1
                    if progress[0] - report_at >= 1:
                        fps = (count[0] - report_count) / (progress[0] - report_at)
                        report_at, report_count = progress[0], count[0]
                    rate = f' · {fps:.1f} FPS' if fps is not None else ''
                    with publication:
                        if self.allowed() and not ended.is_set():
                            self.status = f'Screen streaming · {out_w}×{out_h} · {"hardware" if hardware else "software"} decode{rate}'
            except (OSError, ValueError):
                pass
            finally:
                ended.set()
                try: sock.shutdown(socket.SHUT_RDWR)
                except OSError: pass

        def error_output():
            for line in process.stderr:
                message = line.decode(errors='replace').strip()
                errors.append(message[:160])
                # FFmpeg can log a rejected packet and keep running. Do not
                # mistake a previously decoded frame for a healthy decoder.
                if hardware and 'failed to send packet to decoder' in message.lower():
                    decoder_failed.set()
                if len(errors) > 8:
                    errors.pop(0)

        def watchdog():
            while not ended.wait(.25) and not self.stopped.is_set():
                if not self.allowed():
                    self.frames.clear()
                    process.kill()
                    try: sock.shutdown(socket.SHUT_RDWR)
                    except OSError: pass
                    return
                if (decoder_failed.is_set() or (input_at[0] > progress[0] and time.monotonic()-progress[0] > 3) or
                        (not count[0] and time.monotonic()-began > 6)):
                    stalled.set()
                    process.kill()
                    try: sock.shutdown(socket.SHUT_RDWR)
                    except OSError: pass
                    return
        readers = [threading.Thread(target=target, daemon=True) for target in (output, error_output, watchdog)]
        for reader in readers: reader.start()
        try:
            configured = False
            while not self.stopped.is_set() and not ended.is_set():
                if not select.select([sock], [], [], .25)[0]:
                    if self.allowed() and input_at[0] <= progress[0]:
                        self.frames.keep_alive()
                    continue
                config, packet = read_packet(sock)
                if config:
                    configured = True
                elif not configured:
                    raise ValueError('Missing H.264 configuration')
                else:
                    input_at[0] = time.monotonic()
                    if not hardware:
                        packet += ACCESS_UNIT_END
                view = memoryview(packet)
                while view and not self.stopped.is_set():
                    written = process.stdin.write(view)
                    if not written:
                        raise ConnectionError('Video decoder closed input')
                    view = view[written:]
        finally:
            ended.set()
            crashed = process.poll() not in (None, 0)
            process.kill()
            process.wait(timeout=2)
            for reader in readers: reader.join(timeout=1)
            for pipe in (process.stdin, process.stdout, process.stderr): pipe.close()
            self.process = None
            self.frames.clear()
            if hardware and (not count[0] or crashed or stalled.is_set() or decoder_failed.is_set()):
                self.hardware_failed = True
            if errors and not self.stopped.is_set():
                self.decoder_error = errors[-1]
                self.status = 'Video decoder: ' + self.decoder_error

    def _run(self):
        delay = 1
        try:
            while not self.stopped.is_set():
                if not self.allowed() or not self.mirror.enabled or self.mirror.busy:
                    self.status = 'Waiting for screen sharing'
                    self.stopped.wait(.2)
                    continue
                before = self.decoded
                self.status = 'Connecting to the screen…'
                try:
                    with self.mirror.stream(self.stopped, self.allowed) as sock:
                        self.sock = sock
                        self._decode(sock, dimensions(sock))
                    self.status = 'Screen disconnected. Retrying…'
                except InterruptedError:
                    continue
                except (OSError, ValueError, ImportError, subprocess.SubprocessError) as error:
                    self.status = str(error) if isinstance(error, (ConnectionError, ValueError)) else 'Check Wireless debugging. Retrying…'
                finally:
                    self.streaming = False
                    self.sock = None
                    self.frames.clear()
                delay = 1 if self.decoded > before else min(6, delay*2)
                self.stopped.wait(delay)
        finally:
            self.frames.close()

    def close(self):
        self.stopped.set()
        sock, process = self.sock, self.process
        if sock:
            try: sock.shutdown(socket.SHUT_RDWR)
            except OSError: pass
            sock.close()
        if process:
            try: process.kill()
            except OSError: pass
        # The worker owns its resources. Never join a network operation on Tk's thread.
