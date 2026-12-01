"""Windows IPv4 binding primitives; authorization belongs to the isolated test entry."""
import ctypes
import ipaddress
import socket
import struct
import sys


class TestNetworkUnavailable(Exception):
    pass


def _windows_ipv4_assignments():
    """Read local address/index/netmask facts without discovery or shell commands."""
    if sys.platform != "win32":
        raise TestNetworkUnavailable("unsupported_platform")

    class Row(ctypes.Structure):
        _fields_ = [(name, ctypes.c_uint32) for name in
                    ("address", "index", "mask", "broadcast", "reassembly")]
        _fields_ += [("unused", ctypes.c_uint16), ("kind", ctypes.c_uint16)]

    query = ctypes.WinDLL("iphlpapi.dll").GetIpAddrTable
    query.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint32), ctypes.c_int]
    query.restype = ctypes.c_uint32
    size = ctypes.c_uint32()
    if query(None, ctypes.byref(size), False) != 122 or not 4 <= size.value <= 1048576:
        raise TestNetworkUnavailable("interface_unverified")
    table = ctypes.create_string_buffer(size.value)
    if query(table, ctypes.byref(size), False) != 0:
        # A concurrent interface change is not a reason to retry.
        raise TestNetworkUnavailable("interface_changed")
    count = ctypes.c_uint32.from_buffer(table).value
    if size.value > len(table) or 4 + count * ctypes.sizeof(Row) > size.value:
        raise TestNetworkUnavailable("interface_unverified")
    result = []
    for offset in range(4, 4 + count * ctypes.sizeof(Row), ctypes.sizeof(Row)):
        row = Row.from_buffer(table, offset)
        if row.kind & (0x08 | 0x40 | 0x80):
            continue
        address = socket.inet_ntoa(struct.pack("=I", row.address))
        mask = socket.inet_ntoa(struct.pack("=I", row.mask))
        result.append((row.index, address, mask))
    return result


def _unicast(value):
    try:
        address = ipaddress.IPv4Address(value)
    except (ipaddress.AddressValueError, TypeError) as error:
        raise TestNetworkUnavailable("ipv4_required") from error
    if (not isinstance(value, str) or str(address) != value or
            not 1 <= address.packed[0] <= 223 or address.is_loopback or address.is_link_local):
        raise TestNetworkUnavailable("ipv4_required")
    return address


def _windows_interface_identity(index):
    if sys.platform != "win32":
        raise TestNetworkUnavailable("unsupported_platform")
    query = ctypes.WinDLL("iphlpapi.dll").ConvertInterfaceIndexToLuid
    query.argtypes = [ctypes.c_uint32, ctypes.POINTER(ctypes.c_uint64)]
    query.restype = ctypes.c_uint32
    luid = ctypes.c_uint64()
    if query(index, ctypes.byref(luid)) != 0 or luid.value == 0:
        raise TestNetworkUnavailable("interface_unverified")
    return luid.value


class PermittedTestNetwork:
    """Source-address plus Windows IP_UNICAST_IF egress constraints for a test.

    This is not peer authentication, ingress-interface proof, cast identity,
    contract agreement, or authorization to use the live protocol.
    """

    def __init__(self, interface_index, local_ipv4, sender_ipv4, permitted_cidr):
        if type(interface_index) is not int or not 1 <= interface_index <= 0xffffff:
            raise TestNetworkUnavailable("interface_required")
        local, sender = _unicast(local_ipv4), _unicast(sender_ipv4)
        try:
            if not isinstance(permitted_cidr, str):
                raise ValueError()
            permitted = ipaddress.IPv4Network(permitted_cidr, strict=True)
        except (ValueError, TypeError) as error:
            raise TestNetworkUnavailable("network_required") from error
        # Deliberately limited to a directly attached, explicitly permitted test LAN.
        if not 1 <= permitted.prefixlen <= 30 or local == sender or any(
                address not in permitted or address in
                (permitted.network_address, permitted.broadcast_address) for address in (local, sender)):
            raise TestNetworkUnavailable("network_not_permitted")
        self._index = interface_index
        self._local, self._sender, self._permitted = local, sender, permitted
        self._bound_assignment = None

    def discovery_target(self):
        return str(self._sender), 27186

    def tcp_target(self, port):
        if type(port) is not int or not 1 <= port <= 65535:
            raise TestNetworkUnavailable("port_required")
        return str(self._sender), port

    def _assignment(self):
        matches = []
        for index, address, mask in _windows_ipv4_assignments():
            if index != self._index or address != str(self._local):
                continue
            try:
                attached = ipaddress.IPv4Network((address, mask), strict=False)
            except ValueError as error:
                raise TestNetworkUnavailable("interface_unverified") from error
            if (not self._permitted.subnet_of(attached) or self._sender not in attached or
                    self._sender in (attached.network_address, attached.broadcast_address)):
                raise TestNetworkUnavailable("network_not_permitted")
            matches.append((index, address, mask))
        if len(matches) != 1:
            raise TestNetworkUnavailable("interface_unverified")
        return matches[0] + (_windows_interface_identity(self._index),)

    def check_socket(self, transport, peer, local=None):
        if self._bound_assignment is None or self._assignment() != self._bound_assignment:
            raise TestNetworkUnavailable("interface_changed")
        if (not isinstance(peer, tuple) or len(peer) != 2 or self.tcp_target(peer[1]) != peer or
                transport.getpeername() != peer):
            raise TestNetworkUnavailable("peer_unverified")
        bound = transport.getsockname()
        if (not isinstance(bound, tuple) or len(bound) != 2 or bound[0] != str(self._local) or
                type(bound[1]) is not int or not 1 <= bound[1] <= 65535 or
                local is not None and bound != local):
            raise TestNetworkUnavailable("source_binding_unverified")
        option = getattr(socket, "IP_UNICAST_IF", 31)
        if transport.getsockopt(socket.IPPROTO_IP, option, 4) != struct.pack("=I", self._index):
            raise TestNetworkUnavailable("interface_binding_unverified")

    def _bind(self, kind):
        if sys.platform != "win32":
            raise TestNetworkUnavailable("unsupported_platform")
        transport = None
        try:
            assignment = self._assignment()
            if self._bound_assignment is not None and assignment != self._bound_assignment:
                raise TestNetworkUnavailable("interface_changed")
            transport = socket.socket(socket.AF_INET, kind)
            # Windows expects the IPv4 interface index in network byte order.
            option = getattr(socket, "IP_UNICAST_IF", 31)
            index = socket.htonl(self._index)
            # Pass DWORD bytes: Python's signed-int setsockopt overload cannot
            # represent every network-order unsigned interface index.
            encoded = struct.pack("=I", index)
            transport.setsockopt(socket.IPPROTO_IP, option, encoded)
            # Unlike setsockopt, Windows returns this DWORD in host byte order.
            if transport.getsockopt(socket.IPPROTO_IP, option, 4) != struct.pack("=I", self._index):
                raise TestNetworkUnavailable("interface_binding_unverified")
            transport.bind((str(self._local), 0))
            address, port = transport.getsockname()
            if address != str(self._local) or type(port) is not int or not 1 <= port <= 65535:
                raise TestNetworkUnavailable("source_binding_unverified")
            if self._assignment() != assignment:
                raise TestNetworkUnavailable("interface_changed")
            transport.setblocking(False)
            self._bound_assignment = assignment
            return transport
        except (OSError, ValueError, OverflowError) as error:
            if transport is not None:
                transport.close()
            raise TestNetworkUnavailable("bind_failed") from error
        except BaseException:
            if transport is not None:
                transport.close()
            raise

    def bind_discovery_socket(self):
        """Return one unconnected UDP socket; caller owns close, deadlines and one probe."""
        return self._bind(socket.SOCK_DGRAM)

    def bind_tcp_socket(self):
        """Return one unconnected TCP socket; caller owns close and bounded connect."""
        return self._bind(socket.SOCK_STREAM)
