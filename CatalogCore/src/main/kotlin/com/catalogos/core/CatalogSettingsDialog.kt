package com.catalogos.core

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Diálogo programático de ajustes y "Fuentes permitidas" aislado por catálogo.
 *
 * Se construye sin recursos XML para que los 4 módulos compartan la misma implementación
 * sin colisiones de IDs ni dependencia de `requiresResources = true`.
 */
object CatalogSettingsDialog {

    fun show(context: Context, provider: BaseCatalogProvider) {
        val profile = provider.profile
        val storage = provider.storage
        val classifier = provider.classifier

        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val subtitle = TextView(context).apply {
            text = "Configuración aislada para \"${profile.displayName}\" (ID: ${profile.catalogId}). " +
                "Los cambios aquí no afectan a los demás catálogos."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#B0B0B0"))
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(subtitle)

        // --- Campos opcionales específicos de cada catálogo ---
        var aniListUserInput: EditText? = null
        var tmdbKeyInput: EditText? = null
        var tmdbLangInput: EditText? = null
        var westernAnimSwitch: Switch? = null
        val countryCheckboxes = linkedMapOf<String, CheckBox>()
        var minPopularityInput: EditText? = null

        if (profile.supportsAniListUsername) {
            root.addView(sectionLabel(context, "Usuario público de AniList (opcional)"))
            aniListUserInput = EditText(context).apply {
                hint = "Usuario público de AniList (ej. tu_usuario)"
                setText(storage.getAniListUsername())
                isSingleLine = true
            }
            root.addView(aniListUserInput)
            root.addView(
                helperText(
                    context,
                    "Si indicas un usuario público, se mostrarán tus filas Viendo y Planificando."
                )
            )
        }

        if (profile.requiresTmdbKey) {
            root.addView(sectionLabel(context, "Clave de TMDB (v3 o v4)"))
            tmdbKeyInput = EditText(context).apply {
                hint = "TMDB API Key (v3) o Read Access Token (v4)"
                setText(storage.getTmdbApiKey())
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                isSingleLine = true
            }
            root.addView(tmdbKeyInput)
            root.addView(
                helperText(
                    context,
                    "Puedes obtener una clave gratuita en themoviedb.org/settings/api. " +
                        "Prisma tiene prioridad. En otros hosts puedes dejar el campo vacío si hay una clave de compilación."
                )
            )

            root.addView(sectionLabel(context, "Idioma de los metadatos de TMDB"))
            tmdbLangInput = EditText(context).apply {
                hint = "Idioma TMDB (ej. es-MX, es-ES)"
                setText(storage.getTmdbLanguage(profile.defaultTmdbLanguage))
                isSingleLine = true
            }
            root.addView(tmdbLangInput)
        }

        if (profile.allowWesternAnimationToggle) {
            westernAnimSwitch = Switch(context).apply {
                text = "Incluir animación occidental (excluye anime)"
                isChecked = storage.getIncludeWesternAnimation()
                setPadding(0, dp(8), 0, dp(4))
            }
            root.addView(westernAnimSwitch)
        }

        if (profile.allowAsianCountryFilters) {
            root.addView(sectionLabel(context, "Países de doramas (TMDB)"))
            val enabledLangs = storage.getEnabledLanguages(profile.defaultEnabledOriginalLanguages).toSet()
            val countries = listOf(
                "ko" to "Corea del Sur (ko)",
                "zh" to "China (zh)",
                "ja" to "Japón (ja)",
                "th" to "Tailandia (th)"
            )
            for ((code, label) in countries) {
                val cb = CheckBox(context).apply {
                    text = label
                    isChecked = enabledLangs.contains(code)
                }
                countryCheckboxes[code] = cb
                root.addView(cb)
            }
            root.addView(
                helperText(
                    context,
                    "Se comprueban el país de origen y el idioma original. Por defecto solo se incluye Corea del Sur."
                )
            )

            root.addView(sectionLabel(context, "Popularidad mínima en TMDB"))
            root.addView(helperText(context,
                    "En Inicio se ocultan los títulos por debajo de este valor salvo que la página quede vacía. " +
                        "Usa 0 para desactivar el filtro."
            ))
            minPopularityInput = EditText(context).apply {
                hint = "Popularidad mínima en TMDB (0 = sin filtro)"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(storage.getMinPopularity(profile.defaultMinPopularity).toString())
                isSingleLine = true
            }
            root.addView(minPopularityInput)
        }

        var currentItems = classifier.listInstalledProviders()
        val defaultNames = classifier.defaultNames(currentItems.map { it.provider.name })
        root.addView(sectionLabel(context, "Nombres exactos de proveedores (Capa 2, separados por coma)"))
        val aliasesInput = EditText(context).apply {
            hint = defaultNames.joinToString(", ")
            setText(storage.getCustomAliases(defaultNames).joinToString(", "))
            minLines = 2
            maxLines = 4
        }
        root.addView(aliasesInput)

        // --- Capa 3: Fuentes permitidas ---
        root.addView(sectionLabel(context, "Fuentes permitidas (Capa 3)"))

        val counterText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(counterText)

        root.addView(sectionLabel(context, "Buscar en proveedores instalados"))
        val searchInput = EditText(context).apply {
            hint = "Buscar proveedor instalado..."
            isSingleLine = true
        }
        root.addView(searchInput)

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val allowAllBtn = Button(context).apply {
            text = "Permitir todos"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val blockAllBtn = Button(context).apply {
            text = "Bloquear todos"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resetBtn = Button(context).apply {
            text = "Por defecto"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        actionsRow.addView(allowAllBtn)
        actionsRow.addView(blockAllBtn)
        actionsRow.addView(resetBtn)
        root.addView(actionsRow)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260)
            )
            addView(listContainer)
        }
        root.addView(listScroll)


        fun updateCounter() {
            val allowedCount = currentItems.count { it.allowed }
            counterText.text = "$allowedCount de ${currentItems.size} proveedores permitidos en este catálogo."
        }

        fun renderList(filter: String) {
            listContainer.removeAllViews()
            val normFilter = filter.trim().lowercase()
            val visible = if (normFilter.isEmpty()) {
                currentItems
            } else {
                currentItems.filter { item ->
                    item.provider.name.lowercase().contains(normFilter) ||
                        item.provider.lang.lowercase().contains(normFilter) ||
                        item.provider.supportedTypes.any { it.name.lowercase().contains(normFilter) }
                }
            }

            if (visible.isEmpty()) {
                val empty = TextView(context).apply {
                    text = if (currentItems.isEmpty()) {
                        "No se detectaron otros proveedores instalados en CloudStream."
                    } else {
                        "Sin resultados para \"$filter\"."
                    }
                    setPadding(dp(4), dp(12), dp(4), dp(12))
                    setTextColor(Color.parseColor("#9E9E9E"))
                }
                listContainer.addView(empty)
                updateCounter()
                return
            }

            for (item in visible) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(2), dp(4), dp(2), dp(6))
                }

                val checkBox = CheckBox(context).apply {
                    text = "${item.provider.name} [${item.provider.lang.uppercase()}]"
                    isChecked = item.allowed
                    setOnCheckedChangeListener { _, isChecked ->
                        classifier.setAllowed(item.key, isChecked)
                        currentItems = classifier.listInstalledProviders()
                        updateCounter()
                    }
                }
                row.addView(checkBox)

                val typesLabel = if (item.provider.supportedTypes.isEmpty()) {
                    "sin tipos"
                } else {
                    item.provider.supportedTypes.joinToString(", ") { it.name }
                }
                val reasonLabel = when (item.effectiveReason) {
                    MatchReason.ALIAS_MATCH -> "Alias"
                    MatchReason.USER_ALLOWED -> "Manual"
                    MatchReason.USER_DENIED -> "Bloqueado"
                    MatchReason.NONE -> "No coincide"
                }
                val details = TextView(context).apply {
                    text = "    $typesLabel · $reasonLabel"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor("#9E9E9E"))
                }
                row.addView(details)

                val divider = View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(Color.parseColor("#33FFFFFF"))
                }
                row.addView(divider)

                listContainer.addView(row)
            }
            updateCounter()
        }

        allowAllBtn.setOnClickListener {
            classifier.allowAll()
            currentItems = classifier.listInstalledProviders()
            renderList(searchInput.text.toString())
        }

        blockAllBtn.setOnClickListener {
            classifier.blockAll()
            currentItems = classifier.listInstalledProviders()
            renderList(searchInput.text.toString())
        }

        resetBtn.setOnClickListener {
            aliasesInput.setText(defaultNames.joinToString(", "))
            classifier.resetToDefaults()
            currentItems = classifier.listInstalledProviders()
            renderList(searchInput.text.toString())
            Toast.makeText(context, "Nombres y fuentes predeterminados restaurados", Toast.LENGTH_SHORT).show()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        renderList("")

        val outerScroll = ScrollView(context).apply {
            addView(root)
        }

        AlertDialog.Builder(context)
            .setTitle("${profile.displayName} · Ajustes")
            .setView(outerScroll)
            .setPositiveButton("Guardar") { _, _ ->
                aniListUserInput?.let { storage.setAniListUsername(it.text.toString()) }
                tmdbKeyInput?.let { storage.setTmdbApiKey(it.text.toString()) }
                tmdbLangInput?.let {
                    val v = it.text.toString().trim()
                    storage.setTmdbLanguage(v.ifEmpty { profile.defaultTmdbLanguage })
                }
                westernAnimSwitch?.let { storage.setIncludeWesternAnimation(it.isChecked) }

                if (countryCheckboxes.isNotEmpty()) {
                    val selected = countryCheckboxes.filterValues { it.isChecked }.keys.toList()
                    if (selected.isEmpty()) {
                        storage.setEnabledLanguages(profile.defaultEnabledOriginalLanguages)
                        Toast.makeText(
                            context,
                            "Debes dejar al menos un país; se restauró ${profile.defaultEnabledOriginalLanguages.joinToString()}",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        storage.setEnabledLanguages(selected)
                    }
                }
                minPopularityInput?.let { input ->
                    val value = input.text.toString().trim().replace(',', '.').toDoubleOrNull() ?: profile.defaultMinPopularity
                    storage.setMinPopularity(value)
                }

                val aliases = aliasesInput.text.toString()
                    .split(",", "\n", ";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (aliases.isEmpty() || aliases == defaultNames) {
                    storage.resetCustomAliases()
                } else {
                    storage.setCustomAliases(aliases)
                }

                provider.clearCache()
                Toast.makeText(context, "Ajustes guardados para ${profile.displayName}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun sectionLabel(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 18, 0, 6)
        }
    }

    private fun helperText(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#9E9E9E"))
            setPadding(0, 2, 0, 8)
        }
    }
}
