package cash.p.terminal.trezorkit.transport

import cash.p.terminal.trezorkit.TrezorException

open class TrezorUsbPermissionException :
    TrezorException("USB permission for Trezor device was not granted")
