package com.yuybox.app.ui

import com.yuybox.app.service.ConnectionStatus

internal enum class ConnectionAction { CONNECT, DISCONNECT, WAIT }

internal fun connectionAction(status: ConnectionStatus, busy: Boolean) = when (status) {
    ConnectionStatus.STARTED, ConnectionStatus.STARTING -> ConnectionAction.DISCONNECT
    ConnectionStatus.STOPPING -> ConnectionAction.WAIT
    ConnectionStatus.STOPPED, ConnectionStatus.FAILED -> if (busy) ConnectionAction.WAIT else ConnectionAction.CONNECT
}
