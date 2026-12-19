import unittest
import phone


class WirelessSetupTest(unittest.TestCase):
    def test_picks_a_wireless_phone_without_picking_local_emulator(self):
        devices = "List of devices attached\nemulator-5580\tdevice\nadb-poco._adb-tls-connect._tcp\tdevice\n"
        self.assertEqual(phone.choose(devices), "adb-poco._adb-tls-connect._tcp")

    def test_rejects_missing_unauthorized_or_ambiguous_devices(self):
        for devices in ["emulator-5580 device", "poco unauthorized", "one device\ntwo device", "192.168.1.7:42001 offline"]:
            with self.assertRaises(ValueError):
                phone.choose(devices)

    def test_wifi_and_tailscale_endpoints(self):
        for endpoint in ["192.168.1.30:39567", "100.95.171.71:41234", "10.0.0.4:34567"]:
            self.assertEqual(phone.address(endpoint), endpoint)

    def test_does_not_pass_arbitrary_addresses_or_args_to_adb(self):
        for endpoint in ["---", "example.com:1234", "8.8.8.8:5555", "100.95.171.71:66000", "10.0.0.1:0"]:
            with self.assertRaises(ValueError):
                phone.address(endpoint)

    def test_same_device_over_usb_and_paired_wifi_prefers_wifi(self):
        devices = "handset device\n10.0.0.4:38123 device"
        self.assertEqual(phone.choose(devices, lambda serial: "handset"), "10.0.0.4:38123")

    def test_uncertain_identity_never_selects_another_phone(self):
        devices = "handset device\n10.0.0.4:38123 device"
        for identify in [lambda s: s, lambda s: "", lambda s: "unknown"]:
            with self.assertRaises(ValueError):
                phone.choose(devices, identify)
