package ru.ozero.enginewarp

data class EndpointPreset(val id: String, val name: String, val endpoint: String)

object EndpointPresets {
    val ALL: List<EndpointPreset> = listOf(
        EndpointPreset("engage_2408", "engage:2408", "engage.cloudflareclient.com:2408"),
        EndpointPreset("engage_4500", "engage:4500", "engage.cloudflareclient.com:4500"),
        EndpointPreset("engage_500", "engage:500", "engage.cloudflareclient.com:500"),
        EndpointPreset("ip_192_2408", "192.1:2408", "162.159.192.1:2408"),
        EndpointPreset("ip_193_2408", "193.1:2408", "162.159.193.1:2408"),
        EndpointPreset("ip_195_2408", "195.1:2408", "162.159.195.1:2408"),
        EndpointPreset("ip_193_4500", "193.10:4500", "162.159.193.10:4500"),
        EndpointPreset("ip_193_1701", "193.10:1701", "162.159.193.10:1701"),
        EndpointPreset("ip_193_500", "193.10:500", "162.159.193.10:500"),
        EndpointPreset("ip_193_854", "193.10:854", "162.159.193.10:854"),
    )
}
