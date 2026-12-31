package com.clashflux.android.model

import kotlinx.serialization.Serializable

@Serializable
data class ProxyNode(
    val name: String,
    val type: String,
    val delay: Int? = null,
    val isTesting: Boolean = false,
)

@Serializable
data class ProxyGroup(
    val name: String,
    val type: String,
    val now: String,
    val all: List<ProxyNode> = emptyList(),
)
