"""Zero-dependency Windows Win32 HID backend via ctypes (hid.dll, setupapi.dll, kernel32.dll)."""

from __future__ import annotations

import ctypes
from ctypes import wintypes
from dataclasses import dataclass

if not hasattr(ctypes, "WinDLL"):
    raise ImportError("tools.win_hid is only supported on Windows")

_kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
_setupapi = ctypes.WinDLL("setupapi", use_last_error=True)
_hid = ctypes.WinDLL("hid", use_last_error=True)

INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
DIGCF_PRESENT = 0x00000002
DIGCF_DEVICEINTERFACE = 0x00000010

GENERIC_READ = 0x80000000
GENERIC_WRITE = 0x40000000
FILE_SHARE_READ = 0x00000001
FILE_SHARE_WRITE = 0x00000002
OPEN_EXISTING = 3
FILE_FLAG_OVERLAPPED = 0x40000000

WAIT_OBJECT_0 = 0x00000000
WAIT_TIMEOUT = 0x00000102
ERROR_INSUFFICIENT_BUFFER = 122
ERROR_NO_MORE_ITEMS = 259
ERROR_OPERATION_ABORTED = 995
ERROR_IO_PENDING = 997
HIDP_STATUS_SUCCESS = 0x00110000


class GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", wintypes.DWORD),
        ("Data2", wintypes.WORD),
        ("Data3", wintypes.WORD),
        ("Data4", ctypes.c_ubyte * 8),
    ]


class SP_DEVICE_INTERFACE_DATA(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.DWORD),
        ("InterfaceClassGuid", GUID),
        ("Flags", wintypes.DWORD),
        ("Reserved", ctypes.c_size_t),
    ]


class HIDD_ATTRIBUTES(ctypes.Structure):
    _fields_ = [
        ("Size", wintypes.ULONG),
        ("VendorID", wintypes.USHORT),
        ("ProductID", wintypes.USHORT),
        ("VersionNumber", wintypes.USHORT),
    ]


class HIDP_CAPS(ctypes.Structure):
    _fields_ = [
        ("Usage", wintypes.USHORT),
        ("UsagePage", wintypes.USHORT),
        ("InputReportByteLength", wintypes.USHORT),
        ("OutputReportByteLength", wintypes.USHORT),
        ("FeatureReportByteLength", wintypes.USHORT),
        ("Reserved", wintypes.USHORT * 17),
        ("NumberLinkCollectionNodes", wintypes.USHORT),
        ("NumberInputButtonCaps", wintypes.USHORT),
        ("NumberInputValueCaps", wintypes.USHORT),
        ("NumberInputDataIndices", wintypes.USHORT),
        ("NumberOutputButtonCaps", wintypes.USHORT),
        ("NumberOutputValueCaps", wintypes.USHORT),
        ("NumberOutputDataIndices", wintypes.USHORT),
        ("NumberFeatureButtonCaps", wintypes.USHORT),
        ("NumberFeatureValueCaps", wintypes.USHORT),
        ("NumberFeatureDataIndices", wintypes.USHORT),
    ]


class OVERLAPPED(ctypes.Structure):
    _fields_ = [
        ("Internal", ctypes.c_size_t),
        ("InternalHigh", ctypes.c_size_t),
        ("Offset", wintypes.DWORD),
        ("OffsetHigh", wintypes.DWORD),
        ("hEvent", wintypes.HANDLE),
    ]


# hid.dll prototypes
_hid.HidD_GetHidGuid.argtypes = [ctypes.POINTER(GUID)]
_hid.HidD_GetHidGuid.restype = None

_hid.HidD_GetAttributes.argtypes = [wintypes.HANDLE, ctypes.POINTER(HIDD_ATTRIBUTES)]
_hid.HidD_GetAttributes.restype = wintypes.BOOLEAN

_hid.HidD_GetProductString.argtypes = [wintypes.HANDLE, ctypes.c_void_p, wintypes.ULONG]
_hid.HidD_GetProductString.restype = wintypes.BOOLEAN

_hid.HidD_GetPreparsedData.argtypes = [wintypes.HANDLE, ctypes.POINTER(ctypes.c_void_p)]
_hid.HidD_GetPreparsedData.restype = wintypes.BOOLEAN

_hid.HidD_FreePreparsedData.argtypes = [ctypes.c_void_p]
_hid.HidD_FreePreparsedData.restype = wintypes.BOOLEAN

_hid.HidP_GetCaps.argtypes = [ctypes.c_void_p, ctypes.POINTER(HIDP_CAPS)]
_hid.HidP_GetCaps.restype = ctypes.c_long

_hid.HidD_SetNumInputBuffers.argtypes = [wintypes.HANDLE, wintypes.ULONG]
_hid.HidD_SetNumInputBuffers.restype = wintypes.BOOLEAN

# setupapi.dll prototypes
_setupapi.SetupDiGetClassDevsW.argtypes = [
    ctypes.POINTER(GUID),
    wintypes.LPCWSTR,
    wintypes.HWND,
    wintypes.DWORD,
]
_setupapi.SetupDiGetClassDevsW.restype = ctypes.c_void_p

_setupapi.SetupDiEnumDeviceInterfaces.argtypes = [
    ctypes.c_void_p,
    ctypes.c_void_p,
    ctypes.POINTER(GUID),
    wintypes.DWORD,
    ctypes.POINTER(SP_DEVICE_INTERFACE_DATA),
]
_setupapi.SetupDiEnumDeviceInterfaces.restype = wintypes.BOOL

_setupapi.SetupDiGetDeviceInterfaceDetailW.argtypes = [
    ctypes.c_void_p,
    ctypes.POINTER(SP_DEVICE_INTERFACE_DATA),
    ctypes.c_void_p,
    wintypes.DWORD,
    ctypes.POINTER(wintypes.DWORD),
    ctypes.c_void_p,
]
_setupapi.SetupDiGetDeviceInterfaceDetailW.restype = wintypes.BOOL

_setupapi.SetupDiDestroyDeviceInfoList.argtypes = [ctypes.c_void_p]
_setupapi.SetupDiDestroyDeviceInfoList.restype = wintypes.BOOL

# kernel32.dll prototypes
_kernel32.CreateFileW.argtypes = [
    wintypes.LPCWSTR,
    wintypes.DWORD,
    wintypes.DWORD,
    ctypes.c_void_p,
    wintypes.DWORD,
    wintypes.DWORD,
    wintypes.HANDLE,
]
_kernel32.CreateFileW.restype = wintypes.HANDLE

_kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
_kernel32.CloseHandle.restype = wintypes.BOOL

_kernel32.ReadFile.argtypes = [
    wintypes.HANDLE,
    ctypes.c_void_p,
    wintypes.DWORD,
    ctypes.POINTER(wintypes.DWORD),
    ctypes.POINTER(OVERLAPPED),
]
_kernel32.ReadFile.restype = wintypes.BOOL

_kernel32.WriteFile.argtypes = [
    wintypes.HANDLE,
    ctypes.c_void_p,
    wintypes.DWORD,
    ctypes.POINTER(wintypes.DWORD),
    ctypes.POINTER(OVERLAPPED),
]
_kernel32.WriteFile.restype = wintypes.BOOL

_kernel32.CreateEventW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL, wintypes.LPCWSTR]
_kernel32.CreateEventW.restype = wintypes.HANDLE

_kernel32.ResetEvent.argtypes = [wintypes.HANDLE]
_kernel32.ResetEvent.restype = wintypes.BOOL

_kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
_kernel32.WaitForSingleObject.restype = wintypes.DWORD

_kernel32.GetOverlappedResult.argtypes = [
    wintypes.HANDLE,
    ctypes.POINTER(OVERLAPPED),
    ctypes.POINTER(wintypes.DWORD),
    wintypes.BOOL,
]
_kernel32.GetOverlappedResult.restype = wintypes.BOOL

_kernel32.CancelIoEx.argtypes = [wintypes.HANDLE, ctypes.POINTER(OVERLAPPED)]
_kernel32.CancelIoEx.restype = wintypes.BOOL


@dataclass(frozen=True)
class HidDeviceInfo:
    """Metadata describing an enumerated Windows HID interface."""

    path: str
    vendor_id: int
    product_id: int
    version_number: int
    product_string: str
    usage_page: int
    usage: int
    input_report_length: int
    output_report_length: int


def _query_caps(handle: int) -> HIDP_CAPS | None:
    preparsed = ctypes.c_void_p()
    if not _hid.HidD_GetPreparsedData(handle, ctypes.byref(preparsed)):
        return None
    try:
        caps = HIDP_CAPS()
        if _hid.HidP_GetCaps(preparsed, ctypes.byref(caps)) != HIDP_STATUS_SUCCESS:
            return None
        return caps
    finally:
        _hid.HidD_FreePreparsedData(preparsed)


def _query_product_string(handle: int) -> str:
    buf = ctypes.create_unicode_buffer(256)
    if _hid.HidD_GetProductString(handle, buf, ctypes.sizeof(buf)):
        return buf.value
    return ""


def _open_handle(path: str, desired_access: int, flags: int) -> int:
    return _kernel32.CreateFileW(
        path,
        desired_access,
        FILE_SHARE_READ | FILE_SHARE_WRITE,
        None,
        OPEN_EXISTING,
        flags,
        None,
    )


def enumerate_hid_devices(vid: int | None = None, pid: int | None = None) -> list[HidDeviceInfo]:
    """Enumerate present Windows HID interfaces, optionally filtered by VID/PID."""
    hid_guid = GUID()
    _hid.HidD_GetHidGuid(ctypes.byref(hid_guid))

    dev_info = _setupapi.SetupDiGetClassDevsW(
        ctypes.byref(hid_guid),
        None,
        None,
        DIGCF_PRESENT | DIGCF_DEVICEINTERFACE,
    )
    if dev_info == INVALID_HANDLE_VALUE or dev_info is None:
        err = ctypes.get_last_error()
        raise OSError(f"SetupDiGetClassDevsW failed (Win32 error {err})")

    results: list[HidDeviceInfo] = []
    detail_cb_size = 8 if ctypes.sizeof(ctypes.c_void_p) == 8 else 6
    try:
        index = 0
        while True:
            iface_data = SP_DEVICE_INTERFACE_DATA()
            iface_data.cbSize = ctypes.sizeof(SP_DEVICE_INTERFACE_DATA)
            if not _setupapi.SetupDiEnumDeviceInterfaces(
                dev_info, None, ctypes.byref(hid_guid), index, ctypes.byref(iface_data)
            ):
                err = ctypes.get_last_error()
                if err == ERROR_NO_MORE_ITEMS:
                    break
                raise OSError(f"SetupDiEnumDeviceInterfaces failed (Win32 error {err})")
            index += 1

            req_size = wintypes.DWORD(0)
            _setupapi.SetupDiGetDeviceInterfaceDetailW(
                dev_info, ctypes.byref(iface_data), None, 0, ctypes.byref(req_size), None
            )
            err = ctypes.get_last_error()
            if err != ERROR_INSUFFICIENT_BUFFER or req_size.value < 6:
                continue

            detail_buf = ctypes.create_string_buffer(req_size.value)
            ctypes.cast(detail_buf, ctypes.POINTER(wintypes.DWORD))[0] = detail_cb_size
            if not _setupapi.SetupDiGetDeviceInterfaceDetailW(
                dev_info,
                ctypes.byref(iface_data),
                detail_buf,
                req_size.value,
                None,
                None,
            ):
                continue

            path = ctypes.wstring_at(ctypes.addressof(detail_buf) + 4)
            # Access=0 allows querying attributes/caps even on exclusive keyboard/mouse handles.
            handle = _open_handle(path, 0, 0)
            if handle == INVALID_HANDLE_VALUE or handle is None:
                continue
            try:
                attrs = HIDD_ATTRIBUTES()
                attrs.Size = ctypes.sizeof(HIDD_ATTRIBUTES)
                if not _hid.HidD_GetAttributes(handle, ctypes.byref(attrs)):
                    continue
                if vid is not None and attrs.VendorID != vid:
                    continue
                if pid is not None and attrs.ProductID != pid:
                    continue
                caps = _query_caps(handle)
                results.append(
                    HidDeviceInfo(
                        path=path,
                        vendor_id=int(attrs.VendorID),
                        product_id=int(attrs.ProductID),
                        version_number=int(attrs.VersionNumber),
                        product_string=_query_product_string(handle),
                        usage_page=int(caps.UsagePage) if caps else 0,
                        usage=int(caps.Usage) if caps else 0,
                        input_report_length=int(caps.InputReportByteLength) if caps else 64,
                        output_report_length=int(caps.OutputReportByteLength) if caps else 64,
                    )
                )
            finally:
                _kernel32.CloseHandle(handle)
    finally:
        _setupapi.SetupDiDestroyDeviceInfoList(dev_info)

    return results


class WinHidDevice:
    """Overlapped Win32 HID device handle supporting non-blocking/timeout reads and writes."""

    def __init__(self, path: str) -> None:
        self.path = path
        self.writable = True
        handle = _open_handle(path, GENERIC_READ | GENERIC_WRITE, FILE_FLAG_OVERLAPPED)
        if handle == INVALID_HANDLE_VALUE or handle is None:
            self.writable = False
            handle = _open_handle(path, GENERIC_READ, FILE_FLAG_OVERLAPPED)
            if handle == INVALID_HANDLE_VALUE or handle is None:
                err = ctypes.get_last_error()
                raise OSError(f"Failed to open HID device '{path}' (Win32 error {err})")

        self._handle: int | None = handle
        self._read_event: int | None = _kernel32.CreateEventW(None, True, False, None)
        self._write_event: int | None = _kernel32.CreateEventW(None, True, False, None)
        if not self._read_event or not self._write_event:
            self.close()
            raise OSError("CreateEventW failed for WinHidDevice")

        caps = _query_caps(handle)
        self.input_report_length = max(1, int(caps.InputReportByteLength)) if caps else 64
        self.output_report_length = max(1, int(caps.OutputReportByteLength)) if caps else 64
        self.product_string = _query_product_string(handle)
        # Keep kernel HID ring buffer minimal (2 reports) to prevent stale input lag.
        _hid.HidD_SetNumInputBuffers(handle, 2)

    def read(self, size: int | None = None, timeout: int = 50) -> bytes:
        if self._handle is None or self._read_event is None:
            raise OSError("HID device is closed")

        buf_len = max(size or 0, self.input_report_length)
        buf = ctypes.create_string_buffer(buf_len)
        transferred = wintypes.DWORD(0)
        ov = OVERLAPPED()
        ov.hEvent = self._read_event
        _kernel32.ResetEvent(self._read_event)

        ok = _kernel32.ReadFile(
            self._handle, buf, buf_len, ctypes.byref(transferred), ctypes.byref(ov)
        )
        if ok:
            return buf.raw[: transferred.value]

        err = ctypes.get_last_error()
        if err != ERROR_IO_PENDING:
            raise OSError(f"HID ReadFile failed (Win32 error {err})")

        wait_ms = max(0, int(timeout))
        wait_res = _kernel32.WaitForSingleObject(self._read_event, wait_ms)
        if wait_res == WAIT_OBJECT_0:
            if not _kernel32.GetOverlappedResult(
                self._handle, ctypes.byref(ov), ctypes.byref(transferred), False
            ):
                res_err = ctypes.get_last_error()
                raise OSError(f"HID GetOverlappedResult(read) failed (Win32 error {res_err})")
            return buf.raw[: transferred.value]

        if wait_res == WAIT_TIMEOUT:
            _kernel32.CancelIoEx(self._handle, ctypes.byref(ov))
            if _kernel32.GetOverlappedResult(
                self._handle, ctypes.byref(ov), ctypes.byref(transferred), True
            ):
                return buf.raw[: transferred.value]
            cancel_err = ctypes.get_last_error()
            if cancel_err == ERROR_OPERATION_ABORTED:
                return b""
            raise OSError(f"HID read cancel failed (Win32 error {cancel_err})")

        _kernel32.CancelIoEx(self._handle, ctypes.byref(ov))
        _kernel32.GetOverlappedResult(self._handle, ctypes.byref(ov), ctypes.byref(transferred), True)
        raise OSError(f"WaitForSingleObject(read) returned {wait_res}")

    def write(self, data: bytes | bytearray, timeout: int = 200) -> int:
        if self._handle is None or self._write_event is None:
            raise OSError("HID device is closed")
        if not self.writable:
            raise OSError("HID device was opened read-only; LED write unsupported")

        payload = bytes(data)
        target_len = self.output_report_length
        if len(payload) < target_len:
            payload = payload + b"\x00" * (target_len - len(payload))
        elif len(payload) > target_len:
            payload = payload[:target_len]

        buf = ctypes.create_string_buffer(payload, target_len)
        transferred = wintypes.DWORD(0)
        ov = OVERLAPPED()
        ov.hEvent = self._write_event
        _kernel32.ResetEvent(self._write_event)

        ok = _kernel32.WriteFile(
            self._handle, buf, target_len, ctypes.byref(transferred), ctypes.byref(ov)
        )
        if ok:
            return int(transferred.value)

        err = ctypes.get_last_error()
        if err != ERROR_IO_PENDING:
            raise OSError(f"HID WriteFile failed (Win32 error {err})")

        wait_res = _kernel32.WaitForSingleObject(self._write_event, max(0, int(timeout)))
        if wait_res == WAIT_OBJECT_0:
            if not _kernel32.GetOverlappedResult(
                self._handle, ctypes.byref(ov), ctypes.byref(transferred), False
            ):
                res_err = ctypes.get_last_error()
                raise OSError(f"HID GetOverlappedResult(write) failed (Win32 error {res_err})")
            return int(transferred.value)

        _kernel32.CancelIoEx(self._handle, ctypes.byref(ov))
        _kernel32.GetOverlappedResult(self._handle, ctypes.byref(ov), ctypes.byref(transferred), True)
        raise OSError(f"HID write timed out or failed (wait={wait_res})")

    def close(self) -> None:
        if self._handle is not None:
            _kernel32.CloseHandle(self._handle)
            self._handle = None
        if self._read_event is not None:
            _kernel32.CloseHandle(self._read_event)
            self._read_event = None
        if self._write_event is not None:
            _kernel32.CloseHandle(self._write_event)
            self._write_event = None

    def __enter__(self) -> WinHidDevice:
        return self

    def __exit__(self, *args: object) -> None:
        self.close()
