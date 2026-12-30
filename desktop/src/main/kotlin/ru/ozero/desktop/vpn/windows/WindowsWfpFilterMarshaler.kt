package ru.ozero.desktop.vpn.windows

import ru.ozero.desktop.vpn.windows.WindowsWfpNativeMemory.wideString
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.ByteBlob
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.DisplayData
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard.FilterSpec
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.Guid
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpAction
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpActionUnion
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpFilter
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpFilterCondition
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpFilterContext
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpValue
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.WfpValueUnion

internal fun WindowsEgressGuard.marshalFilterStructure(
    spec: FilterSpec,
    filterProvider: Guid?,
    filterSubLayer: Guid,
): Pair<WfpFilter, List<Any>> {
    require(spec.weightType == FWP_UINT8 && spec.weight in 0..15) {
        "WFP filter weight must be a UINT8 range identifier from 0 to 15"
    }
    val filter = WfpFilter()
    val nameMemory = wideString("Ozero WFP ${spec.label.take(180)}")
    val descriptionMemory = wideString(spec.descriptionOverride ?: "Owner-scoped persistent egress guard filter")
    val retained = mutableListOf<Any>().apply {
        add(nameMemory)
        add(descriptionMemory)
        filterProvider?.let(::add)
        add(filterSubLayer)
        add(spec.layer)
    }
    val conditionArray = marshalConditions(spec, retained)

    filter.filterKey = Guid.from(spec.key)
    filter.displayData = DisplayData().also {
        it.name = nameMemory
        it.description = descriptionMemory
    }
    filter.flags = spec.flags
    filter.providerKey = filterProvider?.pointer
    filter.providerData = ByteBlob()
    filter.layerKey = spec.layer
    filter.subLayerKey = filterSubLayer
    filter.weight = WfpValue().also {
        it.type = spec.weightType
        it.value = WfpValueUnion().apply {
            setType("uint8")
            uint8 = spec.weight.toByte()
        }
    }
    filter.numFilterConditions = spec.conditions.size
    filter.filterCondition = conditionArray?.firstOrNull()?.pointer
    filter.action = WfpAction().also { action ->
        action.type = spec.action
        action.value = WfpActionUnion().apply {
            setType("filterType")
            filterType = Guid.NULL
        }
    }
    filter.context = WfpFilterContext().also {
        it.setType("rawContext")
        it.rawContext = 0L
    }
    filter.reserved = null
    filter.filterId = 0L
    filter.effectiveWeight = WfpValue()
    filter.write()
    return filter to retained
}

private fun marshalConditions(spec: FilterSpec, retained: MutableList<Any>): Array<WfpFilterCondition>? {
    if (spec.conditions.isEmpty()) return null
    @Suppress("UNCHECKED_CAST")
    val array = WfpFilterCondition().toArray(spec.conditions.size) as Array<WfpFilterCondition>
    spec.conditions.forEachIndexed { index, condition ->
        array[index].fieldKey = condition.fieldKey
        array[index].matchType = condition.matchType
        array[index].conditionValue.type = condition.type
        array[index].conditionValue.value = condition.value
        array[index].write()
        retained.addAll(condition.retained)
    }
    retained.add(array)
    return array
}
