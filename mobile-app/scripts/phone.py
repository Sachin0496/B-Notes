#!/usr/bin/env python3
"""Select one authorized phone (USB cable or Wireless debugging), or pair it over Wi-Fi."""
import argparse
import getpass
import ipaddress
import os
import re
import subprocess
import sys


def wireless(device):
    return ":" in device or "._adb-tls-connect." in device


def choose(devices, identify=None, prefer_usb=False):
    connected = []
    for line in devices.splitlines():
        fields = line.split()
        if len(fields) >= 2 and fields[1] == "device" and not fields[0].startswith("emulator-"):
            connected.append(fields[0])
    if len(connected) > 1:
        # A paired handset can have two ADB transports while the cable is attached.
        # Pick one only when all transports belong to one confirmed handset: the cable when
        # prefer_usb (it keeps working in airplane mode), otherwise the wireless transport.
        if identify is not None:
            serials = {identify(device).strip().lower() for device in connected}
            if len(serials) == 1 and not serials.intersection({"", "unknown", "null"}):
                for device in connected:
                    if wireless(device) != prefer_usb:
                        return device
        raise ValueError("Multiple phones connected. Unplug the others, or enter this phone’s address in Wi-Fi setup.")
    if not connected:
        raise ValueError("No phone connected. Plug the phone in with a USB cable and allow USB debugging.")
    return connected[0]


def address(endpoint):
    ip, _, port = endpoint.strip().rpartition(":")
    try:
        parsed = ipaddress.IPv4Address(ip)
        if (not any(parsed in ipaddress.ip_network(network) for network in
                    ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10"))
                or not port.isdecimal() or not 1 <= int(port) <= 65535):
            raise ValueError
    except ValueError:
        raise ValueError("Enter the Wi-Fi or Tailscale IPv4 address and port shown on your phone.") from None
    return f"{parsed}:{int(port)}"


def run_adb(*args, stdin=None):
    result = subprocess.run(["adb", *args], input=stdin, text=True, capture_output=True, timeout=25)
    if result.returncode:
        raise ValueError("Android did not accept the connection. Check the address and try again.")
    return result.stdout.strip()


def current_phone(prefer_usb=False):
    return os.environ.get("ANDROID_SERIAL") or choose(
        run_adb("devices"), lambda device: run_adb("-s", device, "shell", "getprop", "ro.serialno"),
        prefer_usb,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--pair")
    mode.add_argument("--connect")
    mode.add_argument("--usb", action="store_true", help="Prefer the USB cable when the phone is also on Wi-Fi")
    args = parser.parse_args()
    try:
        if args.pair:
            endpoint = address(args.pair)
            code = getpass.getpass("Pairing code: ") if sys.stdin.isatty() else sys.stdin.readline().strip()
            if not re.fullmatch("[0-9]{6}", code):
                raise ValueError("Enter the six digits from the pairing pop-up.")
            if "Successfully paired" not in run_adb("pair", endpoint, stdin=code + "\n"):
                raise ValueError("Pairing failed. Reopen the pairing pop-up and use the new port and code.")
            print("Paired. Connect the phone or enter the main Wireless debugging address.")
        elif args.connect:
            endpoint = address(args.connect)
            run_adb("connect", endpoint)
            if run_adb("-s", endpoint, "get-state") != "device":
                raise ValueError("Use the connection port on the main Wireless debugging screen.")
            print(endpoint)
        else:
            print(current_phone(prefer_usb=args.usb))
    except (ValueError, OSError, subprocess.TimeoutExpired) as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
