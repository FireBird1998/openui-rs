#!/usr/bin/env python3
"""Run the WebAssembly scheduling check in an installed headless browser."""
import argparse
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from queue import Empty, SimpleQueue
import signal
import subprocess
import tempfile
from threading import Thread


ROOT = Path(__file__).resolve().parents[1]
PAGE = '/crates/openui-wasm/js/tool-provider-scheduling.html'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('engine', choices=['chromium', 'firefox'])
    parser.add_argument('executable', help='path to the installed browser executable')
    args = parser.parse_args()
    if not (ROOT / 'target/wasm-pkg/web/openui_wasm_bg.wasm').is_file():
        parser.error('build the web package with scripts/wasm.sh first')
    results = SimpleQueue()

    class Handler(SimpleHTTPRequestHandler):
        def do_POST(self):
            if self.path != '/result':
                self.send_error(404)
                return
            result = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            self.send_response(204)
            self.end_headers()
            results.put(result)

        def log_message(self, *_args):
            pass

    with (tempfile.TemporaryDirectory(prefix='browser-scheduling-') as profile,
          ThreadingHTTPServer(('127.0.0.1', 0), partial(Handler, directory=ROOT)) as server):
        url = f'http://127.0.0.1:{server.server_port}{PAGE}?report'
        # Every request but the page's own goes to a closed loopback port, so a
        # fresh profile can't reach the browser maker's services.
        if args.engine == 'firefox':
            Path(profile, 'user.js').write_text('\n'.join([
                'user_pref("network.proxy.type", 1);',
                'user_pref("network.proxy.http", "127.0.0.1");',
                'user_pref("network.proxy.http_port", 9);',
                'user_pref("network.proxy.ssl", "127.0.0.1");',
                'user_pref("network.proxy.ssl_port", 9);',
                'user_pref("network.proxy.no_proxies_on", "127.0.0.1");',
                'user_pref("network.proxy.allow_hijacking_localhost", false);',
                'user_pref("network.captive-portal-service.enabled", false);',
                'user_pref("network.connectivity-service.enabled", false);',
                'user_pref("datareporting.healthreport.uploadEnabled", false);',
                'user_pref("datareporting.policy.dataSubmissionEnabled", false);',
                'user_pref("toolkit.telemetry.enabled", false);',
                'user_pref("app.update.enabled", false);',
                'user_pref("browser.safebrowsing.malware.enabled", false);',
                'user_pref("browser.safebrowsing.phishing.enabled", false);',
                'user_pref("extensions.update.enabled", false);',
                '']))
            flags = ['--headless', '--no-remote', '--profile', profile]
        else:
            flags = ['--headless', '--no-first-run', '--no-default-browser-check', '--disable-background-networking',
                     '--disable-component-update', '--disable-sync', '--proxy-server=http://127.0.0.1:9',
                     f'--user-data-dir={profile}']
        # Firefox writes crash reports to the user's own library unless told not to.
        env = {**os.environ, 'MOZ_CRASHREPORTER_DISABLE': '1'}
        serving = Thread(target=server.serve_forever, daemon=True)
        serving.start()
        try:
            with subprocess.Popen([args.executable, *flags, url], start_new_session=True, env=env) as browser:
                try:
                    for _ in range(30):
                        try:
                            result = results.get(timeout=1)
                            print(json.dumps(result))
                            return 0 if result['passed'] else 1
                        except Empty:
                            if browser.poll() is not None:
                                parser.exit(1, f'browser exited with status {browser.returncode} before reporting\n')
                    parser.exit(1, 'browser did not report within 30 seconds\n')
                finally:
                    try:
                        os.killpg(browser.pid, signal.SIGTERM)
                        browser.wait(timeout=5)
                    except (ProcessLookupError, subprocess.TimeoutExpired):
                        pass
                    # The group leader can exit while its children live on: end them all.
                    try:
                        os.killpg(browser.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
        finally:
            server.shutdown()
            serving.join()


if __name__ == '__main__':
    raise SystemExit(main())
