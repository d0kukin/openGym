#!/usr/bin/env python3
"""An HRS peripheral for Android Emulator's local netsim. Requires bumble 0.0.236."""
import argparse
import asyncio
import struct
from pathlib import Path

from bumble import att, gatt, hci
from bumble.device import Device
from bumble.transport import open_transport


def synthetic_packet(index, steady=False):
    # Missing contact with and without RR, then contact without RR. Never put a real log here.
    if not steady and index % 60 == 8:
        return bytes.fromhex("14 60 80 02 7F 02")
    if not steady and index % 60 == 9:
        return bytes.fromhex("04 60")
    if not steady and index % 60 == 10:
        return bytes.fromhex("06 60")
    if not steady and index % 60 == 11:
        return bytes.fromhex("16 60 40 06")
    # Each five seconds at 96 bpm carries eight ordered intervals, including equal packets.
    count = (2, 1, 2, 1, 2)[index % 5]
    return bytes([0x16, 96]) + struct.pack("<H", 640) * count


def delay_subscription_ack(server, heart, delay_ms):
    # Apply the CCCD immediately, but let the first notifications precede ATT Write Response.
    async def write(bearer, value):
        server.write_cccd(bearer, heart, value)
        await asyncio.sleep(delay_ms / 1000)

    value = att.AttributeValueV2(read=lambda bearer: server.read_cccd(bearer, heart), write=write)
    heart.descriptors = [gatt.Descriptor("2902", att.Attribute.READABLE | att.Attribute.WRITEABLE, value)]


async def serve(port, disconnect_after, silent_after, steady, ack_delay_ms):
    async with await open_transport(f"android-netsim:127.0.0.1:{port}") as link:
        device = Device.with_hci("Lab virtual HRM", hci.Address("F1:F2:F3:F4:F5:F6"), link.source, link.sink)
        heart = gatt.Characteristic(
            "2A37", gatt.Characteristic.Properties.NOTIFY, gatt.Characteristic.Permissions(0)
        )
        if ack_delay_ms:
            delay_subscription_ack(device.gatt_server, heart, ack_delay_ms)
        battery = gatt.Characteristic(
            "2A19", gatt.Characteristic.Properties.READ, gatt.Characteristic.Permissions.READABLE, b"\x4b"
        )
        device.add_service(gatt.Service("180D", [heart]))
        device.add_service(gatt.Service("180F", [battery]))
        subscribed = asyncio.Event()
        peer = None

        @device.on(device.EVENT_CONNECTION)
        def connected(connection):
            print("Connected", flush=True)

            @connection.on(connection.EVENT_DISCONNECTION)
            def disconnected(_reason):
                subscribed.clear()
                print("Disconnected", flush=True)

        @heart.on(heart.EVENT_SUBSCRIPTION)
        def subscription(connection, notify, indicate):
            nonlocal peer
            peer = connection
            if notify:
                subscribed.set()
                print("Subscribed", flush=True)
            else:
                subscribed.clear()

        await device.power_on()
        name = b"Lab virtual HRM"
        advertisement = bytes.fromhex("02 01 06 05 03 0D 18 0F 18") + bytes([len(name) + 1, 9]) + name
        await device.start_advertising(advertising_data=advertisement, auto_restart=True)
        print("Advertising a synthetic HRS device", flush=True)
        index = 0
        while True:
            await subscribed.wait()
            if disconnect_after and index == disconnect_after:
                disconnect_after = 0
                subscribed.clear()
                await peer.disconnect()
                continue
            if silent_after and index == silent_after:
                silent_after = 0
                subscribed.clear()
                print("Notifications paused until a new subscription", flush=True)
                continue
            await device.notify_subscribers(heart, synthetic_packet(index, steady))
            index += 1
            if index % 10 == 0:
                print(f"Notifications sent: {index}", flush=True)
            await asyncio.sleep(1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, help="Local netsim gRPC port (default from /tmp/netsim.ini)")
    parser.add_argument("--disconnect-after", type=int, default=0, help="Interrupt the link once after N notifications")
    parser.add_argument("--silent-after", type=int, default=0, help="Stop notifying once without dropping the link")
    parser.add_argument("--steady", action="store_true", help="Generate continuous RR without contact-loss examples")
    parser.add_argument("--ack-delay-ms", type=int, default=0, help="Delay the HRS subscription response by 0–5000 ms")
    args = parser.parse_args()
    if not 0 <= args.ack_delay_ms <= 5000:
        parser.error("--ack-delay-ms must be between 0 and 5000")
    if not args.port:
        config = dict(line.split("=", 1) for line in Path("/tmp/netsim.ini").read_text().splitlines() if "=" in line)
        args.port = int(config["grpc.port"])
    try:
        asyncio.run(serve(args.port, args.disconnect_after, args.silent_after, args.steady, args.ack_delay_ms))
    except KeyboardInterrupt:
        pass
