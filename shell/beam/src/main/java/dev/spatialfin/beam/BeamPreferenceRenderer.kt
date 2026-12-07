package dev.spatialfin.beam

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextOverflow
import dev.jdtech.jellyfin.settings.R as SettingsR
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference as PreferenceBackend
import dev.jdtech.jellyfin.settings.presentation.models.Preference
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceCategory
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceInfo
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceLongInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceStringInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSwitch

/**
 * Renders a single [Preference] using Beam phone-appropriate controls. Writes
 * go straight to [AppPreferences] — there is no Beam [SettingsViewModel] to
 * round-trip through — so each row's state is held in a local [rememberSaveable]
 * seeded from the current stored value and kept in sync on change.
 *
 * Preference types that don't translate to a simple phone row (PreferenceAppLanguage,
 * PreferenceVoicePicker, PreferenceSmartLanguage, PreferenceMultiSelect,
 * PreferenceFloatInput, PreferenceInfo) are deliberately ignored here. Categories
 * that need them fall back to hand-rolled composables in BeamSettingsScreen.kt.
 */
@Composable
internal fun BeamPreferenceRow(
    preference: Preference,
    appPreferences: AppPreferences,
) {
    if (!preference.enabled) return
    when (preference) {
        is PreferenceSwitch -> BeamRenderSwitch(preference, appPreferences)
        is PreferenceSelect -> BeamRenderSelect(preference, appPreferences)
        is PreferenceIntSelect -> BeamRenderIntSelect(preference, appPreferences)
        is PreferenceIntInput -> BeamRenderIntInput(preference, appPreferences)
        is PreferenceLongInput -> BeamRenderLongInput(preference, appPreferences)
        is PreferenceStringInput -> BeamRenderStringInput(preference, appPreferences)
        is PreferenceInfo -> BeamRenderInfo(preference)
        is PreferenceCategory -> BeamRenderCategoryAction(preference)
        else -> Unit
    }
}

@Composable
private fun BeamRenderInfo(preference: PreferenceInfo) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(preference.title, style = MaterialTheme.typography.bodyLarge)
        Text(
            preference.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BeamRenderSwitch(preference: PreferenceSwitch, appPreferences: AppPreferences) {
    var checked by rememberSaveable(preference.backendPreference.backendName) {
        mutableStateOf(appPreferences.getValue(preference.backendPreference))
    }
    Row(
        modifier = Modifier.fillMaxWidth().wrapContentHeight(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(preference.nameStringResource), style = MaterialTheme.typography.bodyLarge)
            preference.descriptionStringRes?.let { descRes ->
                Text(
                    stringResource(descRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = { newValue ->
                checked = newValue
                appPreferences.setValue(preference.backendPreference, newValue)
                preference.onClick(preference.copy(value = newValue))
            },
        )
    }
}

/**
 * Select rows in the declarative tree carry a `Preference<String?>` backend —
 * even when the underlying stored value is a `Long` (e.g. `playerMaxBitrate`)
 * that was unsafe-cast at the declaration site. Mirrors the same Long-aware
 * branch used by SettingsViewModel.computePreferences() so Beam's renderer
 * handles both cases without crashing.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BeamRenderSelect(preference: PreferenceSelect, appPreferences: AppPreferences) {
    val rawNames = stringArrayResource(preference.options)
    val rawValues = stringArrayResource(preference.optionValues)
    val shortNames = preference.shortOptionsRes?.let { stringArrayResource(it) }
    // "null" here is the "clear this preference" sentinel — rendered as an empty
    // string value that BeamRenderSelect maps back to null on persist.
    val nullLabel = stringResource(SettingsR.string.pref_language_none)
    val names = if (preference.optionsIncludeNull) listOf(nullLabel) + rawNames.toList() else rawNames.toList()
    val values = if (preference.optionsIncludeNull) listOf("") + rawValues.toList() else rawValues.toList()
    val isLongBacked = remember(preference.backendPreference) {
        (preference.backendPreference as PreferenceBackend<*>).defaultValue is Long
    }
    var internalRaw by rememberSaveable(preference.backendPreference.backendName) {
        mutableStateOf(
            if (isLongBacked) {
                @Suppress("UNCHECKED_CAST")
                appPreferences.getValue(preference.backendPreference as PreferenceBackend<Long>).toString()
            } else {
                appPreferences.getValue(preference.backendPreference)
            }
        )
    }
    val currentRaw = preference.value ?: internalRaw
    val normalizedCurrent = if (preference.optionsIncludeNull && currentRaw.isNullOrEmpty()) "" else currentRaw.orEmpty()
    val currentLabel = values.indexOf(normalizedCurrent).takeIf { it >= 0 }?.let { names[it] }
        ?: currentRaw.orEmpty()

    val persist: (String) -> Unit = { optionValue ->
        val storedValue = if (preference.optionsIncludeNull && optionValue.isEmpty()) null else optionValue
        internalRaw = storedValue
        if (preference.autoPersist) {
            if (isLongBacked) {
                @Suppress("UNCHECKED_CAST")
                appPreferences.setValue(
                    preference.backendPreference as PreferenceBackend<Long>,
                    storedValue?.toLongOrNull() ?: 0L,
                )
            } else {
                appPreferences.setValue(preference.backendPreference, storedValue)
            }
        }
        preference.onUpdate(storedValue)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "${stringResource(preference.nameStringResource)} · $currentLabel",
            style = MaterialTheme.typography.bodyLarge,
        )
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Above ~6 options a Row of buttons overflows and scrolls sideways;
        // switch to a dropdown so long catalogues (languages, timezones, etc.)
        // stay usable on phone screens.
        if (names.size > 6) {
            var expanded by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = it },
            ) {
                OutlinedTextField(
                    value = currentLabel,
                    onValueChange = {},
                    readOnly = true,
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    modifier = Modifier
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth(),
                )
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                ) {
                    names.forEachIndexed { index, name ->
                        val optionValue = values.getOrNull(index) ?: return@forEachIndexed
                        DropdownMenuItem(
                            text = { Text(name) },
                            onClick = {
                                persist(optionValue)
                                expanded = false
                            },
                        )
                    }
                }
            }
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                names.forEachIndexed { index, name ->
                    val optionValue = values.getOrNull(index) ?: return@forEachIndexed
                    val buttonLabel = shortNames?.getOrNull(index) ?: name
                    val selected = optionValue == normalizedCurrent
                    FilterChip(
                        selected = selected,
                        onClick = { persist(optionValue) },
                        label = {
                            Text(
                                text = buttonLabel,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = if (selected) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                                )
                            }
                        } else {
                            null
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BeamRenderIntSelect(preference: PreferenceIntSelect, appPreferences: AppPreferences) {
    var internalValue by rememberSaveable(preference.backendPreference.backendName) {
        mutableIntStateOf(appPreferences.getValue(preference.backendPreference))
    }
    val currentValue = preference.value ?: internalValue
    val currentLabel = preference.options.firstOrNull { it.value == currentValue }
        ?.labelRes?.let { stringResource(it) } ?: currentValue.toString()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "${stringResource(preference.nameStringResource)} · $currentLabel",
            style = MaterialTheme.typography.bodyLarge,
        )
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            preference.options.forEach { option ->
                val label = stringResource(option.labelRes)
                val selected = option.value == currentValue
                FilterChip(
                    selected = selected,
                    onClick = {
                        internalValue = option.value
                        appPreferences.setValue(preference.backendPreference, option.value)
                        preference.onUpdate(option.value)
                    },
                    label = {
                        Text(
                            text = label,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = if (selected) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                            )
                        }
                    } else {
                        null
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                )
            }
        }
    }
}

@Composable
private fun BeamRenderIntInput(preference: PreferenceIntInput, appPreferences: AppPreferences) {
    var value by rememberSaveable(preference.backendPreference.backendName) {
        mutableIntStateOf(
            if (preference.value >= 0) {
                preference.value
            } else {
                appPreferences.getValue(preference.backendPreference)
            }
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(preference.nameStringResource), style = MaterialTheme.typography.bodyLarge)
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = value.toString(),
            onValueChange = { raw ->
                val v = raw.toIntOrNull() ?: 0
                value = v
                appPreferences.setValue(preference.backendPreference, v)
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Numeric value") },
            singleLine = true,
        )
    }
}

@Composable
private fun BeamRenderLongInput(preference: PreferenceLongInput, appPreferences: AppPreferences) {
    val divisor = preference.displayDivisor.coerceAtLeast(1L)
    var displayValue by rememberSaveable(preference.backendPreference.backendName) {
        mutableLongStateOf(appPreferences.getValue(preference.backendPreference) / divisor)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(preference.nameStringResource), style = MaterialTheme.typography.bodyLarge)
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = displayValue.toString(),
            onValueChange = { raw ->
                val v = raw.toLongOrNull() ?: 0L
                displayValue = v
                appPreferences.setValue(preference.backendPreference, v * divisor)
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Numeric value") },
            singleLine = true,
        )
    }
}

@Composable
private fun BeamRenderStringInput(preference: PreferenceStringInput, appPreferences: AppPreferences) {
    var value by rememberSaveable(preference.backendPreference.backendName) {
        mutableStateOf(appPreferences.getValue(preference.backendPreference).orEmpty())
    }
    var revealed by rememberSaveable(preference.backendPreference.backendName) { mutableStateOf(false) }
    val placeholder = preference.placeholderRes?.let { stringResource(it) } ?: preference.placeholder.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(preference.nameStringResource), style = MaterialTheme.typography.bodyLarge)
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (preference.secret) {
            val secretState = rememberTextFieldState(initialText = value)
            LaunchedEffect(secretState) {
                snapshotFlow { secretState.text.toString() }.collect { new ->
                    if (new != value) {
                        value = new
                        appPreferences.setValue(preference.backendPreference, new.ifBlank { null })
                    }
                }
            }
            OutlinedSecureTextField(
                state = secretState,
                modifier = Modifier.fillMaxWidth(),
                label = if (placeholder.isNotBlank()) { { Text(placeholder) } } else null,
                textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                trailingIcon = {
                    TextButton(onClick = { revealed = !revealed }) {
                        Text(if (revealed) "Hide" else "Show")
                    }
                },
            )
        } else {
            OutlinedTextField(
                value = value,
                onValueChange = { new ->
                    value = new
                    appPreferences.setValue(preference.backendPreference, new.ifBlank { null })
                },
                modifier = Modifier.fillMaxWidth(),
                label = if (placeholder.isNotBlank()) { { Text(placeholder) } } else null,
                singleLine = true,
            )
        }
    }
}

/**
 * Categories are used in the declarative tree for navigation drill-downs, but
 * here we use them as action rows: clicking invokes `onClick(preference)` which
 * dispatches to whatever the construction site wired (open dialog, fire event,
 * etc). Beam maps this to a full-width button so the row reads as "action"
 * rather than "value you can change."
 */
@Composable
private fun BeamRenderCategoryAction(preference: PreferenceCategory) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable { preference.onClick(preference) }.padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(preference.nameStringResource), style = MaterialTheme.typography.bodyLarge)
        preference.descriptionStringRes?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
