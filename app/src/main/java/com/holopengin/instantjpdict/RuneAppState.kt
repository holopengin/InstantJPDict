package com.holopengin.instantjpdict

/**
 * Gson-serialized mirror of the app-mode `AppUiModel` in
 * `jpdict_ui::app_ui`. Field names must stay in step with the shared Rust
 * struct; defaults cover absent optional fields.
 *
 * [face] is the one host-side extension: the mobile JNI bridge strips it before
 * deserializing `AppUiModel` and applies it as the Rune font family
 * (`sans`/`serif` from shared `SettingsStore`).
 */
internal data class RuneAppUiState(
    val screen: String = "",
    val title: String = "",
    val subtitle: String = "",
    val status: String = "",
    val toast: String? = null,
    val dark: Boolean = false,
    val fab: RuneAppNode? = null,
    val nodes: List<RuneAppNode> = emptyList(),
    val modal: RuneAppNode? = null,
    val manual: RuneManualUi? = null,
    val face: String? = null,
)

/** The manual-lookup screen's pinned field and direction, held outside `nodes`. */
internal data class RuneManualUi(
    val query: String,
    val hint: String,
    val enToJp: Boolean,
    val loading: Boolean,
)

/** One declarative node; `type` and `style` are strings shared with Rust. */
internal data class RuneAppNode(
    val id: String = "",
    val type: String = "",
    val title: String = "",
    val subtitle: String = "",
    val value: String = "",
    val checked: Boolean = false,
    val disabled: Boolean = false,
    val selected: Boolean = false,
    val trailing: String = "",
    val style: String = "",
    val progress: Float = -1f,
    val compact: Boolean = false,
    val min: Float = 0f,
    val max: Float = 0f,
    val step: Float = 0f,
    val children: List<RuneAppNode> = emptyList(),
) {
    companion object {
        fun text(value: String, style: String = "", id: String = "") =
            RuneAppNode(id = id, type = "text", value = value, style = style)

        fun section(title: String, id: String, children: List<RuneAppNode>) =
            RuneAppNode(id = id, type = "section", title = title, children = children)

        fun button(id: String, label: String, style: String = "filled") =
            RuneAppNode(id = id, type = "button", title = label, style = style)

        fun switch(id: String, label: String, checked: Boolean) =
            RuneAppNode(id = id, type = "switch", title = label, checked = checked)

        fun row(id: String, label: String, supporting: String? = null) =
            RuneAppNode(
                id = id, type = "row", title = label,
                subtitle = supporting.orEmpty(), trailing = "chevron",
            )

        fun radio(id: String, label: String, selected: Boolean, supporting: String? = null) =
            RuneAppNode(
                id = id, type = "radio", title = label, selected = selected,
                subtitle = supporting.orEmpty(),
            )

        fun slider(
            id: String,
            label: String,
            value: Float,
            min: Float,
            max: Float,
            step: Float,
            supporting: String = "",
        ) = RuneAppNode(
            id = id, type = "slider", title = label, value = value.toString(),
            subtitle = supporting, min = min, max = max, step = step,
        )
    }
}
