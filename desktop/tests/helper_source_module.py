import importlib.machinery
import importlib.util
from pathlib import Path


DESKTOP = Path(__file__).resolve().parents[1]
HELPER_PATH = DESKTOP / "linux" / "ozero-net-helper"
HELPER_SOURCE_DIRECTORY = DESKTOP / "linux" / "helper-src"


def load_helper_with_sources(*source_names, module_name="ozero_net_helper_source_module"):
    loader = importlib.machinery.SourceFileLoader(module_name, str(HELPER_PATH))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    helper = importlib.util.module_from_spec(spec)
    loader.exec_module(helper)
    for source_name in source_names:
        source_path = HELPER_SOURCE_DIRECTORY / source_name
        source = source_path.read_text(encoding="utf-8")
        exec(compile(source, str(source_path), "exec"), vars(helper))
    return helper
