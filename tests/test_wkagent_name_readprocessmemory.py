"""Regression coverage for the Windows ReadProcessMemory ABI binding."""
import ctypes
import importlib.util
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

SCRIPT = Path(__file__).resolve().parents[1] / "wkagent-name.py"


def load_script():
    spec = importlib.util.spec_from_file_location("wkagent_name_rpm", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ReadProcessMemoryABI(unittest.TestCase):
    def test_size_and_result_match_windows_abi(self):
        with patch.object(ctypes, "windll", MagicMock(), create=True):
            mod = load_script()
        self.assertIs(mod.ReadProcessMemory.argtypes[3], ctypes.c_size_t)
        self.assertIs(mod.ReadProcessMemory.argtypes[4]._type_, ctypes.c_size_t)
        self.assertEqual(ctypes.sizeof(mod.ReadProcessMemory.restype), 4)
        self.assertEqual(ctypes.sizeof(ctypes.c_size_t), ctypes.sizeof(ctypes.c_void_p))

    def test_actual_call_uses_pointer_sized_output_storage(self):
        with patch.object(ctypes, "windll", MagicMock(), create=True):
            mod = load_script()
        mod.OpenProcess.return_value = 1

        def query(_, __, pbi, ___, ____):
            pbi.contents.PebBaseAddress = 0x1000
            return 0

        def read(_, __, ___, requested, count):
            self.assertIs(count._type_, ctypes.c_size_t)
            self.assertEqual(ctypes.sizeof(count.contents), ctypes.sizeof(ctypes.c_void_p))
            count.contents.value = requested
            return 0  # Stop after the first read; never inspect another process.

        mod.NtQueryInformationProcess.side_effect = query
        mod.ReadProcessMemory.side_effect = read
        self.assertIsNone(mod.get_process_cmdline(1))
        mod.ReadProcessMemory.assert_called_once()
        # get_process_cmdline deliberately catches exceptions, so validate outside it as well.
        count = mod.ReadProcessMemory.call_args.args[-1]
        self.assertIs(count._type_, ctypes.c_size_t)
        mod.CloseHandle.assert_called_once_with(1)

    @unittest.skipUnless(sys.platform == "win32", "requires native Windows")
    def test_native_self_process_read(self):
        mod = load_script()
        get_current = ctypes.windll.kernel32.GetCurrentProcess
        get_current.argtypes = []
        get_current.restype = ctypes.c_void_p
        src = ctypes.c_uint64(0x123456789ABCDEF0)
        dst = ctypes.c_uint64()
        count = ctypes.c_size_t()
        ok = mod.ReadProcessMemory(
            get_current(), ctypes.byref(src), ctypes.byref(dst),
            ctypes.sizeof(src), ctypes.byref(count),
        )
        self.assertNotEqual(ok, 0)
        self.assertEqual(count.value, ctypes.sizeof(src))
        self.assertEqual(dst.value, src.value)


if __name__ == "__main__":
    unittest.main()
