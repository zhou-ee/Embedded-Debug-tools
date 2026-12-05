"""Generate a JetBrains plugin repository index from a published Standalone ZIP."""

import argparse
from pathlib import Path
from urllib.parse import quote
import xml.etree.ElementTree as ET
import zipfile

from verify_release import read_plugin_descriptor


def generate_index(archive_path, repository_url, tag, output):
    version = f"V{tag.removeprefix('v')}"
    if not repository_url.startswith("https://") or not tag.startswith("v"):
        raise ValueError("Expected an HTTPS repository URL and a release tag beginning with v")
    if archive_path.name != f"embedded-debug-plugin-{version}-standalone.zip":
        raise ValueError(f"Expected the Standalone archive for {version}")
    with zipfile.ZipFile(archive_path) as archive:
        descriptor = read_plugin_descriptor(archive, version)

    plugin_id = descriptor.findtext("id", "").strip()
    name = descriptor.findtext("name", "").strip()
    compatibility = descriptor.find("idea-version")
    if not plugin_id or not name or compatibility is None or not compatibility.get("since-build"):
        raise ValueError("The plugin descriptor must declare its ID, name and minimum IDE build")

    download_url = f"{repository_url.rstrip('/')}/releases/download/{quote(tag, safe='')}/{quote(archive_path.name)}"
    plugins = ET.Element("plugins")
    plugin = ET.SubElement(plugins, "plugin", id=plugin_id, url=download_url, version=version)
    ET.SubElement(plugin, "idea-version", compatibility.attrib)
    ET.SubElement(plugin, "name").text = name
    ET.indent(plugins)
    output.write_bytes(ET.tostring(plugins, encoding="UTF-8", xml_declaration=True) + b"\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plugin-zip", type=Path, required=True)
    parser.add_argument("--repository-url", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        generate_index(args.plugin_zip, args.repository_url, args.tag, args.output)
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        parser.exit(1, f"{error}\n")
