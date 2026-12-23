import importlib.machinery
import importlib.util
from pathlib import Path
from unittest import mock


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


def pin_systemd_resolved_dns_backend(test_case, *helpers):
    """Run a resolvectl-path test as on a host where systemd-resolved owns DNS.

    The DNS backend otherwise follows the machine running the tests (Debian images
    have no systemd-resolved), so tests for the resolvectl path pin it explicitly.
    The nftables backend has its own tests.
    """
    for helper in helpers:
        for name, value in (
            ("warp_dns_backend", "resolved"),
            ("remove_nft_dns_redirect", None),
            ("validate_resolved_dns_root_exclusive", None),
        ):
            patcher = mock.patch.object(helper, name, return_value=value)
            patcher.start()
            test_case.addCleanup(patcher.stop)


def pin_tunnel_link_index(test_case, *helpers):
    """Provide a synthetic tunnel identity without consulting host interfaces."""
    for helper in helpers:
        patcher = mock.patch.object(helper.socket, "if_nametoindex", return_value=42)
        patcher.start()
        test_case.addCleanup(patcher.stop)
