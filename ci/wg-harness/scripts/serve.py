"""Test web server for the tunnel harness: plain HTTP and HTTPS on the peer
side of the tunnel, serving files from a directory, plus /redirect, which
sends the client from HTTP to the HTTPS copy of a file. Files carry an ETag
and Last-Modified, and "Range: bytes=N-" with a matching If-Range (or none)
gets the rest of the file as a 206, so resumed downloads can be tested."""
import email.utils
import http.server
import os
import socketserver
import ssl
import sys
import threading

root, bind, cert, key = sys.argv[1:5]


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=root, **kwargs)

    def do_GET(self):
        if self.path.startswith("/redirect/"):
            self.send_response(302)
            self.send_header("Location", "https://files.tunnel.test:8443/" + self.path[len("/redirect/"):])
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        path = self.translate_path(self.path)
        if not os.path.isfile(path):
            super().do_GET()
            return
        st = os.stat(path)
        size = st.st_size
        etag = '"%x-%x"' % (size, int(st.st_mtime))
        modified = email.utils.formatdate(st.st_mtime, usegmt=True)
        start = 0
        wanted = self.headers.get("Range", "")
        if_range = self.headers.get("If-Range")
        if wanted.startswith("bytes=") and wanted.endswith("-") and (if_range is None or if_range in (etag, modified)):
            try:
                start = int(wanted[len("bytes="):-1])
            except ValueError:
                start = 0
            if start >= size:
                self.send_response(416)
                self.send_header("Content-Range", "bytes */%d" % size)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
        self.send_response(206 if start else 200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size - start))
        self.send_header("ETag", etag)
        self.send_header("Last-Modified", modified)
        self.send_header("Accept-Ranges", "bytes")
        if start:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, size - 1, size))
        self.end_headers()
        with open(path, "rb") as f:
            f.seek(start)
            try:
                while True:
                    chunk = f.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
                pass

    def log_message(self, fmt, *args):
        pass


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


plain = Server((bind, 8080), Handler)
secure = Server((bind, 8443), Handler)
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain(cert, key)
secure.socket = ctx.wrap_socket(secure.socket, server_side=True)
threading.Thread(target=plain.serve_forever, daemon=True).start()
print("serving on", bind, "8080 and 8443", flush=True)
secure.serve_forever()
