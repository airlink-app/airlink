package com.airlink

import android.app.Application
import com.airlink.transfer.TransferController

class AirLinkApp : Application() {
    val controller by lazy { TransferController(this) }
}
