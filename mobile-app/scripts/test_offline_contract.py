"""Source contract checks. The on-device runner also inspects the installed artifact's manifest."""
from pathlib import Path
from xml.etree import ElementTree
import unittest

ROOT = Path(__file__).resolve().parents[1]

class OfflineContract(unittest.TestCase):
    def test_no_internet_or_backups(self):
        manifest = ElementTree.parse(ROOT / "app/src/main/AndroidManifest.xml")
        namespace = "{http://schemas.android.com/apk/res/android}"
        self.assertFalse(any(n.get(namespace + "name") == "android.permission.INTERNET"
                             for n in manifest.iter("uses-permission")))
        self.assertEqual(manifest.find("application").get(namespace + "allowBackup"), "false")

    def test_protected_characteristics_and_pairing_before_stream(self):
        swift = (ROOT / "mac/BLensPeripheral.swift").read_text()
        self.assertIn(".readEncryptionRequired", swift)
        self.assertIn(".writeEncryptionRequired", swift)
        self.assertEqual(swift.count(".notifyEncryptionRequired"), 2)
        source = (ROOT / "app/src/main/java/com/lenskart/bnotes/audio/BleGlassesSource.kt").read_text()
        self.assertIn("BluetoothDevice.BOND_BONDED", source)
        self.assertIn("createBond()", source)

    def test_revision_used_for_replay(self):
        self.assertIn("QUALITY_REVISION", (ROOT / "app/build.gradle.kts").read_text())
