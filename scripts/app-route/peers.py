"""Loopback-only peers. Each SOCKS sink accepts just the test destination and never forwards."""
import re
import socketserver
import struct
import sys
import threading
from pathlib import Path


class Peer(socketserver.StreamRequestHandler):
    timeout = 10

    def handle(self):
        host = None
        if self.server.label != 'direct':
            version, methods = self.rfile.read(2)
            if version != 5 or 0 not in self.rfile.read(methods):
                return
            self.wfile.write(bytes([5, 0]))
            request = self.rfile.read(4)
            if request == bytes([5, 1, 0, 3]) and self.server.label == 'p_selected':
                host = self.rfile.read(self.rfile.read(1)[0])
                if not re.fullmatch(rb'route-[0-9a-f-]{36}[.]example[.]org', host) or self.rfile.read(2) != struct.pack('!H', 443):
                    return
            elif request != bytes([5, 1, 0, 1]) or self.rfile.read(6) != bytes([10, 0, 2, 2]) + struct.pack('!H', self.server.destination):
                return
            self.wfile.write(bytes([5, 0, 0, 1, 127, 0, 0, 1, 0, 0]))
        if host:
            header = self.rfile.read(5)
            if len(header) != 5 or header[0] != 22:
                return
            hello = self.rfile.read(int.from_bytes(header[3:], 'big'))
            if hello.startswith(b'\x01') and host in hello:
                self.wfile.write(b'domain ' + host.split(b'.', 1)[0] + b'\n')
            return
        challenge = self.rfile.readline(64)
        if not challenge.startswith(b'route-') or not challenge.endswith(b'\n'):
            return
        self.wfile.write(self.server.label.encode('ascii') + b' ' + challenge)


def serve():
    peers = []
    for name in ('direct', 'p_selected', 'p_default'):
        peer = socketserver.ThreadingTCPServer(('127.0.0.1', 0), Peer)
        peers.append(peer)
        peer.label = name
        peer.destination = peers[0].server_address[1]
        threading.Thread(target=peer.serve_forever, daemon=True).start()
    Path(sys.argv[1]).write_text(' '.join(str(p.server_address[1]) for p in peers) + '\n')
    threading.Event().wait()


if __name__ == '__main__':
    serve()
