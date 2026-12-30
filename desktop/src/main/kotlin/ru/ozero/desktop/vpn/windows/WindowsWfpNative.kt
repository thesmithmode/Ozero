package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.Union
import java.util.UUID
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_ACTION_BLOCK
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FWP_MATCH_EQUAL

internal object WindowsWfpNative {
    private const val FWP_EMPTY = 0

    @Structure.FieldOrder("data1", "data2", "data3", "data4")
    internal class Guid : Structure {
        @JvmField var data1: Int = 0

        @JvmField var data2: Short = 0

        @JvmField var data3: Short = 0

        @JvmField var data4: ByteArray = ByteArray(8)

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)

        fun asUuid(): UUID {
            val most = ((data1.toLong() and 0xFFFFFFFFL) shl 32) or
                ((data2.toLong() and 0xFFFFL) shl 16) or (data3.toLong() and 0xFFFFL)
            var least = 0L
            data4.forEach { least = (least shl 8) or (it.toLong() and 0xFFL) }
            return UUID(most, least)
        }

        override fun toString(): String = asUuid().toString()

        companion object {
            val NULL: Guid
                get() = from("00000000-0000-0000-0000-000000000000")
            fun from(value: String): Guid = from(UUID.fromString(value))
            fun from(value: UUID): Guid {
                val guid = Guid()
                guid.data1 = (value.mostSignificantBits ushr 32).toInt()
                guid.data2 = (value.mostSignificantBits ushr 16).toShort()
                guid.data3 = value.mostSignificantBits.toShort()
                guid.data4 = ByteArray(8) { index ->
                    (value.leastSignificantBits ushr (56 - index * 8)).toByte()
                }
                guid.write()
                return guid
            }
        }
    }

    @Structure.FieldOrder(
        "sessionKey",
        "displayData",
        "flags",
        "txnWaitTimeoutInMSec",
        "processId",
        "sid",
        "username",
        "kernelMode",
    )
    internal class WfpSession : Structure() {
        @JvmField var sessionKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var txnWaitTimeoutInMSec: Int = 0

        @JvmField var processId: Int = 0

        @JvmField var sid: Pointer? = null

        @JvmField var username: Pointer? = null

        @JvmField var kernelMode: Int = 0
    }

    @Structure.FieldOrder("name", "description")
    internal class DisplayData : Structure() {
        @JvmField var name: Pointer? = null

        @JvmField var description: Pointer? = null
    }

    @Structure.FieldOrder("size", "data")
    internal class ByteBlob : Structure {
        @JvmField var size: Int = 0

        @JvmField var data: Pointer? = null

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpValue : Structure() {
        @JvmField var type: Int = FWP_EMPTY

        @JvmField var value: WfpValueUnion = WfpValueUnion()
    }

    @Structure.FieldOrder("uint8", "uint16", "uint32", "pointer")
    internal class WfpValueUnion : Union() {
        @JvmField var uint8: Byte = 0

        @JvmField var uint16: Short = 0

        @JvmField var uint32: Int = 0

        @JvmField var pointer: Pointer? = null
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpConditionValue : Structure() {
        @JvmField var type: Int = FWP_EMPTY

        @JvmField var value: ConditionUnion = ConditionUnion()
    }

    @Structure.FieldOrder("uint8", "uint16", "uint32", "pointer")
    internal class ConditionUnion : Union() {
        @JvmField var uint8: Byte = 0

        @JvmField var uint16: Short = 0

        @JvmField var uint32: Int = 0

        @JvmField var pointer: Pointer? = null
    }

    @Structure.FieldOrder("fieldKey", "matchType", "conditionValue")
    internal class WfpFilterCondition : Structure() {
        @JvmField var fieldKey: Guid = Guid.NULL

        @JvmField var matchType: Int = FWP_MATCH_EQUAL

        @JvmField var conditionValue: WfpConditionValue = WfpConditionValue()
    }

    @Structure.FieldOrder("address", "mask")
    internal class V4AddressMask : Structure() {
        @JvmField var address: Int = 0

        @JvmField var mask: Int = 0
    }

    @Structure.FieldOrder("address", "prefixLength")
    internal class V6AddressMask : Structure() {
        @JvmField var address: ByteArray = ByteArray(16)

        @JvmField var prefixLength: Byte = 0
    }

    @Structure.FieldOrder("type", "value")
    internal class WfpAction : Structure() {
        @JvmField var type: Int = FWP_ACTION_BLOCK

        @JvmField var value: WfpActionUnion = WfpActionUnion()
    }

    @Structure.FieldOrder("filterType", "calloutKey")
    internal class WfpActionUnion : Union() {
        @JvmField var filterType: Guid = Guid.NULL

        @JvmField var calloutKey: Guid = Guid.NULL
    }

    @Structure.FieldOrder("rawContext", "providerContextKey")
    internal class WfpFilterContext : Union() {
        @JvmField var rawContext: Long = 0L

        @JvmField var providerContextKey: Guid = Guid.NULL
    }

    @Structure.FieldOrder(
        "filterKey",
        "displayData",
        "flags",
        "providerKey",
        "providerData",
        "layerKey",
        "subLayerKey",
        "weight",
        "numFilterConditions",
        "filterCondition",
        "action",
        "context",
        "reserved",
        "filterId",
        "effectiveWeight",
    )
    internal class WfpFilter : Structure {
        @JvmField var filterKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerKey: Pointer? = null

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var layerKey: Guid = Guid.NULL

        @JvmField var subLayerKey: Guid = Guid.NULL

        @JvmField var weight: WfpValue = WfpValue()

        @JvmField var numFilterConditions: Int = 0

        @JvmField var filterCondition: Pointer? = null

        @JvmField var action: WfpAction = WfpAction()

        @JvmField var context: WfpFilterContext = WfpFilterContext()

        @JvmField var reserved: Pointer? = null

        @JvmField var filterId: Long = 0L

        @JvmField var effectiveWeight: WfpValue = WfpValue()

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("providerKey", "displayData", "flags", "providerData", "serviceName")
    internal class WfpProvider : Structure {
        @JvmField var providerKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var serviceName: Pointer? = null

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder("subLayerKey", "displayData", "flags", "providerKey", "providerData", "weight")
    internal class WfpSublayer : Structure {
        @JvmField var subLayerKey: Guid = Guid.NULL

        @JvmField var displayData: DisplayData = DisplayData()

        @JvmField var flags: Int = 0

        @JvmField var providerKey: Pointer? = null

        @JvmField var providerData: ByteBlob = ByteBlob()

        @JvmField var weight: Short = 0

        constructor() : super()
        constructor(pointer: Pointer) : super(pointer)
    }

    @Structure.FieldOrder(
        "providerKey",
        "layerKey",
        "enumType",
        "flags",
        "providerContextTemplate",
        "numFilterConditions",
        "filterCondition",
        "actionMask",
        "calloutKey",
    )
    internal class FilterEnumTemplate : Structure() {
        @JvmField var providerKey: Pointer? = null

        @JvmField var layerKey: Guid = Guid.NULL

        @JvmField var enumType: Int = 0

        @JvmField var flags: Int = 0

        @JvmField var providerContextTemplate: Pointer? = null

        @JvmField var numFilterConditions: Int = 0

        @JvmField var filterCondition: Pointer? = null

        @JvmField var actionMask: Int = 0

        @JvmField var calloutKey: Pointer? = null
    }
}
