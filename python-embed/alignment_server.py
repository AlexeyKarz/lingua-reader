#!/usr/bin/env python3
"""Optional internal-only worker. No DB credentials or translation API keys needed."""
import argparse
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading

from alignment_experiment import load_model
from semantic_alignment import PassageAligner, NORMALIZATIONS


def handler_for(aligner, token):
    lock = threading.Lock()
    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(15)

        def reply(self, status, value):
            body = json.dumps(value, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            self.reply(200 if self.path == '/health' else 404, {'status': 'UP' if self.path == '/health' else 'NOT_FOUND'})

        def do_POST(self):
            if self.path not in ('/align', '/align-book', '/embed'):
                return self.reply(404, {'error': 'Not found'})
            if token and not hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + token):
                return self.reply(401, {'error': 'Unauthorized'})
            try:
                size = int(self.headers.get('Content-Length', '0'))
                if not 0 < size <= (32000000 if self.path == '/align-book' else 500000):
                    return self.reply(413, {'error': 'Request too large or empty'})
                data = json.loads(self.rfile.read(size))
                for name in (('source',) if self.path == '/embed' else ('source', 'target')):
                    if not isinstance(data[name], list):
                        raise ValueError('Expected sentence list')
                    for s in data[name]:
                        if type(s['id']) is not int or not isinstance(s['text'], str):
                            raise ValueError('Expected integer ID and text')
                if not all(isinstance(data[k], str) for k in (('sourceLang',) if self.path == '/embed' else ('sourceLang', 'targetLang'))):
                    raise ValueError('Expected language codes')
            except (ValueError, KeyError, TypeError):
                return self.reply(400, {'error': 'Invalid alignment request'})
            if not lock.acquire(blocking=False):
                return self.reply(503, {'error': 'Alignment worker busy; retry later'})
            try:
                if self.path == '/embed':
                    sentences = data['source']
                    if not sentences or len(sentences) > 64 or sum(len(s['text']) for s in sentences) > 30000:
                        raise ValueError('Embedding batch exceeds limits')
                    vectors = aligner.encode([s['text'] for s in sentences], data['sourceLang'])
                    self.reply(200, {'model': 'mlMiniLM-' + aligner.normalization + '-windows-v1',
                                     'vectors': [vectors[s['text']].tolist() for s in sentences]})
                else:
                    method = aligner.align_book if self.path == '/align-book' else aligner.align
                    self.reply(200, method(data['source'], data['target'], data['sourceLang'], data['targetLang']))
            except ValueError as error:
                self.reply(422, {'error': str(error)})
            except Exception:
                self.reply(500, {'error': 'Local alignment failed'})
            finally:
                aligner.memory.clear()
                lock.release()

        def log_message(self, format, *args):
            pass  # Do not log request content or credentials.
    return Handler


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', default='127.0.0.1')
    parser.add_argument('--port', type=int, default=8091)
    parser.add_argument('--cache', default='.model-cache/alignment-v1')
    parser.add_argument('--normalization', choices=NORMALIZATIONS,
                        default=os.environ.get('MLR_ALIGNMENT_NORMALIZATION', 'none'))
    args = parser.parse_args()
    token = os.environ.get('MLR_ALIGNMENT_TOKEN', '')
    if args.host not in ('127.0.0.1', 'localhost', '::1') and not token:
        parser.error('Non-loopback binding requires MLR_ALIGNMENT_TOKEN')
    aligner = PassageAligner(load_model(), args.cache, args.normalization)
    server = ThreadingHTTPServer((args.host, args.port), handler_for(aligner, token))
    print('Local semantic alignment worker ready', flush=True)
    server.serve_forever()
