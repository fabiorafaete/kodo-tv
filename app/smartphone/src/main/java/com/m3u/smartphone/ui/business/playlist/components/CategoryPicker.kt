package com.m3u.smartphone.ui.business.playlist.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m3u.business.foryou.categoryLabels
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.model.LocalSpacing
import kotlinx.coroutines.launch

/** One button with the category on the screen, which opens the list of all of them. */
@Composable
internal fun CategoryPicker(
    categories: List<String>,
    selectedCategory: String,
    pinnedCategories: List<String>,
    onChoose: (String) -> Unit,
    onPinOrUnpin: (String) -> Unit,
    onHide: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    val labels = remember(categories) { categories.categoryLabels() }
    var isOpen by rememberSaveable { mutableStateOf(false) }

    OutlinedButton(
        onClick = { isOpen = true },
        contentPadding = PaddingValues(start = spacing.medium, end = spacing.small),
        modifier = modifier
            .heightIn(min = 48.dp)
            .semantics { role = Role.DropdownList }
    ) {
        Text(
            text = stringResource(
                string.feat_playlist_category_current,
                labels[selectedCategory] ?: selectedCategory
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Icon(imageVector = Icons.Rounded.ArrowDropDown, contentDescription = null)
    }

    if (isOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val coroutineScope = rememberCoroutineScope()
        ModalBottomSheet(
            onDismissRequest = { isOpen = false },
            sheetState = sheetState,
        ) {
            CategoryList(
                categories = categories,
                labels = labels,
                selectedCategory = selectedCategory,
                pinnedCategories = pinnedCategories,
                onChoose = { category ->
                    onChoose(category)
                    coroutineScope.launch { sheetState.hide() }.invokeOnCompletion { isOpen = false }
                },
                onPinOrUnpin = onPinOrUnpin,
                onHide = onHide,
            )
        }
    }
}

/**
 * Pinning and hiding have their own mode. A long press on each category would be out of sight, and
 * screen readers would announce it again at every one of them.
 */
@Composable
internal fun CategoryList(
    categories: List<String>,
    labels: Map<String, String>,
    selectedCategory: String,
    pinnedCategories: List<String>,
    onChoose: (String) -> Unit,
    onPinOrUnpin: (String) -> Unit,
    onHide: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacing = LocalSpacing.current
    var isOrganizing by rememberSaveable { mutableStateOf(false) }
    // The list takes a moment to come without them, and a second tap would show them again.
    var hidden by remember { mutableStateOf(emptySet<String>()) }
    // What is pinned goes to the top only when done, not from under the finger or the screen reader.
    val inPlace = remember(isOrganizing) { categories }
    val shown = (if (isOrganizing) inPlace else categories).filterNot { it in hidden }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = spacing.medium, end = spacing.small)
    ) {
        Text(
            text = stringResource(string.feat_playlist_categories),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() }
        )
        TextButton(
            onClick = { isOrganizing = !isOrganizing },
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Text(
                stringResource(
                    if (isOrganizing) string.feat_playlist_categories_done
                    else string.feat_playlist_categories_organize
                )
            )
        }
    }
    LazyColumn(
        // Opens where the person is.
        state = rememberLazyListState(categories.indexOf(selectedCategory).coerceAtLeast(0)),
        contentPadding = WindowInsets.navigationBars.asPaddingValues(),
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
    ) {
        items(shown, key = { it }) { category ->
            val label = labels[category] ?: category
            val isPinned = category in pinnedCategories
            if (isOrganizing) {
                CategoryToOrganize(
                    label = label,
                    isPinned = isPinned,
                    onPinOrUnpin = { onPinOrUnpin(category) },
                    onHide = {
                        hidden = hidden + category
                        onHide(category)
                    },
                )
            } else {
                CategoryOption(
                    label = label,
                    isSelected = category == selectedCategory,
                    isPinned = isPinned,
                    onClick = { onChoose(category) },
                )
            }
        }
    }
}

@Composable
private fun CategoryOption(
    label: String,
    isSelected: Boolean,
    isPinned: Boolean,
    onClick: () -> Unit,
) {
    val spacing = LocalSpacing.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.medium),
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = spacing.medium, vertical = spacing.small)
    ) {
        RadioButton(selected = isSelected, onClick = null)
        CategoryName(label, Modifier.weight(1f))
        if (isPinned) {
            Icon(
                imageVector = Icons.Rounded.PushPin,
                contentDescription = stringResource(string.ui_state_pinned),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(ButtonDefaults.IconSize)
            )
        }
    }
}

@Composable
private fun CategoryToOrganize(
    label: String,
    isPinned: Boolean,
    onPinOrUnpin: () -> Unit,
    onHide: () -> Unit,
) {
    val spacing = LocalSpacing.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = spacing.medium, end = spacing.small)
    ) {
        CategoryName(label, Modifier.weight(1f))
        IconButton(onClick = onPinOrUnpin) {
            Icon(
                imageVector = Icons.Rounded.PushPin,
                contentDescription = stringResource(
                    if (isPinned) string.feat_playlist_category_unpin
                    else string.feat_playlist_category_pin,
                    label
                ),
                tint = if (isPinned) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = onHide) {
            Icon(
                imageVector = Icons.Rounded.VisibilityOff,
                contentDescription = stringResource(string.feat_playlist_category_hide, label),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CategoryName(label: String, modifier: Modifier = Modifier) {
    Text(
        text = label,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}
