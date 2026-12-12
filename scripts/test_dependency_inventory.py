import runpy
from pathlib import Path

import pytest

validate = runpy.run_path(str(Path(__file__).with_name("check-dependency-inventory.py")))["validate"]


def test_inventory_rejects_wrong_ecosystem_and_dangling_references():
    graph = {
        "bomFormat": "CycloneDX",
        "metadata": {"component": {"bom-ref": "root"}},
        "components": [{"bom-ref": "dep", "version": "1", "purl": "pkg:npm/example@1"}],
        "dependencies": [{"ref": "root", "dependsOn": ["dep"]}, {"ref": "dep"}],
    }
    assert validate(graph, "npm") == 1
    with pytest.raises(ValueError):
        validate(graph, "maven")
    with pytest.raises(ValueError):
        validate({**graph, "components": []}, "npm")
    with pytest.raises(ValueError):
        validate({**graph, "components": graph["components"] * 2}, "npm")
    graph["dependencies"][0]["dependsOn"].append("missing")
    with pytest.raises(ValueError):
        validate(graph, "npm")
