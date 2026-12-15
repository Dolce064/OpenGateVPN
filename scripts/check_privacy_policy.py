"""Source policy checks. These do not establish device-level routing or backup behavior."""
from pathlib import Path
import xml.etree.ElementTree as ET

base = Path("app/src/main")
ns = "{http://schemas.android.com/apk/res/android}"
app = ET.parse(base / "AndroidManifest.xml").getroot().find("application")
assert app.get(ns + "allowBackup") == "false"
assert app.get(ns + "fullBackupContent") == "@xml/backup_rules"
assert app.get(ns + "dataExtractionRules") == "@xml/data_extraction_rules"
domains = {"root", "file", "database", "sharedpref", "external",
           "device_root", "device_file", "device_database", "device_sharedpref"}
def check(element):
    assert element is not None
    assert {n.get("domain") for n in element.findall("exclude") if n.get("path") == "."} == domains
    assert not element.findall("include")
check(ET.parse(base / "res/xml/backup_rules.xml").getroot())
modern = ET.parse(base / "res/xml/data_extraction_rules.xml").getroot()
check(modern.find("cloud-backup"))
check(modern.find("device-transfer"))
gradle = Path("app/build.gradle.kts").read_text()
assert 'signingConfigs.getByName("debug")' not in gradle
assert 'dependsOn(requireReleaseSigning)' in gradle
print("Source backup and release signing policies passed.")
