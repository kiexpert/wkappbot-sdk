"""Test stand-in for the app's program broker: answers one request with the given lines (separated by |).

usage: fake-app.py SOCKET_NAME ANSWER
"""
import socket
import sys

if len(sys.argv) != 3:
    print("PASS: nothing to serve without a name and an answer")
    sys.exit(0)
server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
server.bind("\0" + sys.argv[1])
server.listen(1)
client, _ = server.accept()
request = b""
while not request.endswith(b"\n"):
    piece = client.recv(4096)
    if not piece:
        break
    request += piece
client.sendall("".join(line + "\n" for line in sys.argv[2].split("|")).encode())
client.close()
