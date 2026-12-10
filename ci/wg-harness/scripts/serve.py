"""Test web server for the tunnel harness: plain HTTP and HTTPS on the peer
side of the tunnel, serving files from a directory, plus /redirect, which
sends the client from HTTP to the HTTPS copy of a file."""
import http.server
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
        super().do_GET()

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
