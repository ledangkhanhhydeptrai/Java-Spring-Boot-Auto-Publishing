"""Test-only backend: actual HTTP and persistent marker, not Spring Boot."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import os
import signal
import threading
import time
import zipfile

request = Path('/tmp/socialhub-maintenance.request')
status = Path('/tmp/socialhub-maintenance.status')
with zipfile.ZipFile('/app/app.jar') as jar:
    healthy = jar.read('fixture-health.txt') == b'good'

def tick():
    while True:
        try:
            token = request.read_text().strip()
        except FileNotFoundError:
            token = '-'
        state = 'OPEN' if token == '-' else 'DRAINED'
        temp = status.with_suffix('.tmp')
        temp.write_text(f'{state} {token} {os.getpid()} {time.time_ns() // 1000000} 0\n')
        temp.replace(status)
        time.sleep(.2)

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        code = (200 if healthy else 500) if self.path == '/actuator/health' else (503 if request.exists() else 200)
        self.send_response(code)
        self.end_headers()
    def log_message(self, *args):
        pass

# Docker's PID 1 must explicitly handle SIGTERM. Do not change the deployer
# stop guard: a SIGKILL (exit 137) must still abort replacement.
def terminate(signum, frame):
    raise SystemExit(0)

signal.signal(signal.SIGTERM, terminate)
threading.Thread(target=tick, daemon=True).start()
with ThreadingHTTPServer(('0.0.0.0', 10000), Handler) as server:
    server.serve_forever()
