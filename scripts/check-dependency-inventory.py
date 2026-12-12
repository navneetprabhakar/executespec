"""Validate the backend and frontend CycloneDX dependency graphs before CI retention."""

import json
import sys
from pathlib import Path


def validate(document, ecosystem):
    if document.get("bomFormat") != "CycloneDX":
        raise ValueError("Expected a CycloneDX inventory")
    refs = {document["metadata"]["component"]["bom-ref"]}
    components = document["components"]
    if not components:
        raise ValueError("Empty inventory")
    for component in components:
        if not component["version"] or not component["purl"].startswith(f"pkg:{ecosystem}/"):
            raise ValueError("Missing version or unexpected package ecosystem")
        ref = component["bom-ref"]
        if not ref or ref in refs:
            raise ValueError("Empty or duplicate component identity")
        refs.add(ref)
    graph = document["dependencies"]
    if len(graph) != len(refs) or {node["ref"] for node in graph} != refs:
        raise ValueError("Dependency graph does not match the component inventory")
    if any(child not in refs for node in graph for child in node.get("dependsOn", [])):
        raise ValueError("Unresolved dependency reference")
    return len(components)


if __name__ == "__main__":
    for file, ecosystem in zip(sys.argv[1:], ("maven", "npm"), strict=True):
        count = validate(json.loads(Path(file).read_bytes()), ecosystem)
        print(f"{ecosystem} inventory contains {count} components")
