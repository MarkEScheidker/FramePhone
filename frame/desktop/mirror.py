"""Wireless ADB for one authenticated companion. Never use the default device."""
import atexit
from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import threading
import time

VERSION = '3.3.4'
DIGEST = '8588238c9a5a00aa542906b6ec7e6d5541d9ffb9b5d0f6e1bc0e365e2303079e'
PROOF = '/sdcard/Android/data/com.example.framephone/files/frame-session'
REMOTE = '/data/local/tmp/framephone-server.jar'
SERVICE = '_adb-tls-connect._tcp.local.'


def discover(host, stopped):
    """Only accept a port advertised at the IP of the current pinned TLS peer."""
    from zeroconf import ServiceBrowser, ServiceListener, Zeroconf

    class Listener(ServiceListener):
        port = None

        def add_service(self, zc, kind, name):
            info = zc.get_service_info(kind, name, timeout=750)
            if info and host in info.parsed_addresses() and 0 < info.port <= 65535:
                self.port = info.port

        update_service = add_service

        def remove_service(self, zc, kind, name):
            pass

    listener = Listener()
    zc = Zeroconf()
    try:
        browser = ServiceBrowser(zc, SERVICE, listener)
        for _ in range(35):
            if stopped.wait(.1):
                raise InterruptedError()
            if listener.port:
                return listener.port
        raise ConnectionError('Turn on Wireless debugging and use the same Wi-Fi. If needed, enter the connection port.')
    finally:
        zc.close()


def port_number(text):
    if not re.fullmatch('[0-9]{1,5}', text) or not 1 <= int(text) <= 65535:
        raise ValueError('Enter the port after the colon on your phone.')
    return int(text)


@contextmanager
def bridge(home):
    """Own the server process, key directory and forwards. Leave the user's adb alone."""
    home.mkdir(mode=0o700, parents=True, exist_ok=True)
    root = os.environ.get('FRAMEPHONE_RUNTIME_ROOT')
    command = ['adb']
    env = dict(os.environ, HOME=str(home), ANDROID_USER_HOME=str(home/'.android'),
               ADB_MDNS_AUTO_CONNECT='0')
    for key in ('ADB_VENDOR_KEYS', 'ADB_SERVER_SOCKET', 'ANDROID_SERIAL', 'ANDROID_SDK_HOME'):
        env.pop(key, None)
    if root:
        libs = os.environ['FRAMEPHONE_LIBRARY_PATH']
        libs += ''.join(':'+str(p) for p in Path(root,'usr/lib').glob('*-linux-gnu/android'))
        command = [os.environ['FRAMEPHONE_LOADER'], '--library-path', libs, root+'/usr/bin/adb']
    with socket.socket() as probe:
        probe.bind(('127.0.0.1', 0))
        port = probe.getsockname()[1]
    command += ['-P', str(port)]
    server = subprocess.Popen(command+['nodaemon', 'server'], env=env,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    atexit.register(server.kill)
    try:
        for _ in range(50):
            if server.poll() is not None:
                raise OSError('Wireless debugging could not start. Restart FramePhone.')
            try:
                with socket.create_connection(('127.0.0.1', port), timeout=.1):
                    break
            except OSError:
                time.sleep(.04)
        else:
            raise TimeoutError('Wireless debugging took too long to start.')

        def run(*args, code=None, background=False):
            if server.poll() is not None:
                raise ConnectionError('Wireless debugging stopped.')
            if background:
                return subprocess.Popen(command+list(args), env=env, stdin=subprocess.DEVNULL,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            result = subprocess.run(command+list(args), env=env, timeout=8, text=True,
                                    input=(code or '')+'\n', capture_output=True)
            if result.returncode:
                raise ConnectionError('Check Wireless debugging and try again.')
            return result.stdout.strip()

        yield run
    finally:
        server.kill()
        atexit.unregister(server.kill)
        server.wait(timeout=2)


class Mirror:
    def __init__(self, folder, host, session, pin):
        self.home = folder/'wireless'
        self.host, self.session, self.pin = host, session, pin
        self.approval = self.home/'paired'
        try:
            self.enabled = self.approval.read_text().strip() == pin
        except (OSError, UnicodeError):
            self.enabled = False
        self.port = None
        self.stopped = threading.Event()
        self.busy = False
        self.message = ''

    def setup(self, port, code):
        if self.busy:
            return
        port = port_number(port)
        if code and not re.fullmatch('[0-9]{6}', code):
            raise ValueError('Enter the six-digit pairing code.')
        if not code:
            if not self.enabled:
                raise ValueError('Pair this phone first.')
            self.port = port
            self.message = 'Connection port updated.'
            return
        self.busy = True
        self.message = 'Checking the code…'

        def pair():
            try:
                with bridge(self.home) as run:
                    result = run('pair', f'{self.host}:{port}', code=code)
                    if 'Successfully paired to ' not in result:
                        raise ValueError()
                if not self.stopped.is_set():
                    self.approval.write_text(self.pin)
                    self.enabled = True
                    self.message = 'Paired. Close the code on your phone and keep Wireless debugging on.'
            except (OSError, ValueError, subprocess.SubprocessError):
                self.message = 'Pairing failed. Open a new pairing code and enter its port and code.'
            finally:
                self.busy = False

        threading.Thread(target=pair, daemon=True).start()

    @contextmanager
    def stream(self, stopped, allowed):
        jar = Path(os.environ.get('FRAMEPHONE_RUNTIME_ROOT', '/'))/'opt/framephone/scrcpy-server'
        if not jar.is_file() or hashlib.sha256(jar.read_bytes()).hexdigest() != DIGEST:
            raise ValueError('Reinstall FramePhone to restore the screen helper.')
        port = self.port or discover(self.host, stopped)
        target = f'{self.host}:{port}'
        with bridge(self.home) as run:
            if not allowed():
                raise InterruptedError()
            result = run('connect', target)
            if 'connected to ' not in result:
                self.port = None
                raise ConnectionError('Check Wireless debugging and the connection port.')

            def device(*args, **kwargs):
                return run('-s', target, *args, **kwargs)

            if device('shell', 'cat', PROOF) != self.session:
                raise ValueError('Phone verification failed. Reconnect both apps.')
            if not allowed():
                raise InterruptedError()
            device('push', str(jar), REMOTE)
            scid = f'{secrets.randbits(31):08x}'
            local = port_number(device('forward', 'tcp:0', 'localabstract:scrcpy_'+scid))
            if not allowed():
                raise InterruptedError()
            server = device('shell', 'CLASSPATH='+REMOTE, 'app_process', '/',
                            'com.genymobile.scrcpy.Server', VERSION, 'scid='+scid,
                            'audio=false', 'control=false', 'power_on=false', 'cleanup=false',
                            'tunnel_forward=true', 'send_device_meta=false', 'capture_orientation=@0',
                            'max_size=1280', 'max_fps=60', background=True)
            try:
                for _ in range(60):
                    if stopped.wait(.08) or not allowed():
                        raise InterruptedError()
                    if server.poll() is not None:
                        break
                    with socket.create_connection(('127.0.0.1', local), timeout=3) as sock:
                        if sock.recv(1) == b'\0':
                            yield sock
                            return
                raise ConnectionError('Screen helper did not start. Unlock the phone and try again.')
            finally:
                server.kill()
                server.wait(timeout=2)
