"""Send a fixed-rate probe on one PC interface after a Pocket Fit request."""

import argparse
import ipaddress
import socket
import time


PORT = 47993
PACKETS = 200
INTERVAL = 0.1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("interface_ip", type=ipaddress.IPv4Address)
    args = parser.parse_args()
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as server:
        server.bind((str(args.interface_ip), PORT))
        print(f"Listening on {args.interface_ip}:{PORT}", flush=True)
        while True:
            message, peer = server.recvfrom(128)
            command, separator, nonce = message.partition(b" ")
            if command != b"PFRPROBE1" or not separator or len(nonce) != 32:
                continue
            if any(byte not in b"0123456789abcdef" for byte in nonce):
                continue
            print(f"Sending {PACKETS} probes to {peer}", flush=True)
            start = time.monotonic()
            for sequence in range(PACKETS):
                delay = start + sequence * INTERVAL - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                server.sendto(nonce + b" " + str(sequence).encode("ascii"), peer)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
