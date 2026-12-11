package com.lagradost.cloudstream3.ui.collections

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentCollectionsBinding
import com.lagradost.cloudstream3.databinding.ItemCollectionCardBinding
import com.lagradost.cloudstream3.databinding.ItemCollectionPosterBinding
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setUpToolbar
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CollectionsFragment : BaseFragment<FragmentCollectionsBinding>(
    BindingCreator.Inflate(FragmentCollectionsBinding::inflate)
) {
    private var collectionsAdapter: CollectionsAdapter? = null

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    override fun onBindingCreated(binding: FragmentCollectionsBinding) {
        setUpToolbar(R.string.collections_title)

        collectionsAdapter = CollectionsAdapter(
            onEdit = { collection -> showCollectionEditorDialog(collection) },
            onDelete = { collection -> showDeleteConfirmDialog(collection) },
            onAddTitles = { collection -> showAddTitlesDialog(collection) },
            onRandomPick = { collection ->
                val pick = collection.items.randomOrNull()
                if (pick != null) {
                    activity?.loadSearchResult(pick.toSearchResponse())
                } else {
                    showToast(R.string.collections_empty_items_hint, Toast.LENGTH_SHORT)
                }
            },
            onOpenItem = { item ->
                activity?.loadSearchResult(item.toSearchResponse())
            },
            onRemoveItem = { collection, item ->
                showRemoveItemDialog(collection, item)
            },
        )
        binding.collectionsRecycler.adapter = collectionsAdapter

        binding.collectionsCreateFab.setOnClickListener {
            showCollectionEditorDialog(existing = null)
        }

        refreshCollections()
    }

    override fun onResume() {
        super.onResume()
        refreshCollections()
    }

    override fun onDestroyView() {
        collectionsAdapter = null
        super.onDestroyView()
    }

    private fun refreshCollections() {
        val currentBinding = binding ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { CollectionsHelper.getCollections() }
            if (!isAdded) return@launch
            collectionsAdapter?.submitList(list)
            currentBinding.collectionsEmptyState.isVisible = list.isEmpty()
            currentBinding.collectionsRecycler.isVisible = list.isNotEmpty()
        }
    }

    private fun showCollectionEditorDialog(existing: UserCollection?) {
        val ctx = context ?: return
        var selectedBadge = existing?.badge ?: CollectionsHelper.availableBadges.first()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.toPx, 16.toPx, 24.toPx, 8.toPx)
        }

        val nameInput = EditText(ctx).apply {
            hint = ctx.getString(R.string.collections_name_hint)
            setText(existing?.name.orEmpty())
            setSelection(text.length)
        }
        val descInput = EditText(ctx).apply {
            hint = ctx.getString(R.string.collections_desc_hint)
            setText(existing?.description.orEmpty())
        }
        val badgeLabel = TextView(ctx).apply {
            text = ctx.getString(R.string.collections_select_icon)
            textSize = 13f
            setPadding(0, 14.toPx, 0, 6.toPx)
        }

        val chipGroup = ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        for (badge in CollectionsHelper.availableBadges) {
            val chip = Chip(ctx).apply {
                text = badge
                isCheckable = true
                isChecked = badge == selectedBadge
                setOnClickListener { selectedBadge = badge }
            }
            chipGroup.addView(chip)
        }
        val chipScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipGroup)
        }

        root.addView(nameInput)
        root.addView(descInput)
        root.addView(badgeLabel)
        root.addView(chipScroll)

        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(
                if (existing == null) R.string.collections_create_title
                else R.string.collections_rename_title
            )
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = nameInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) return@setPositiveButton
                val desc = descInput.text?.toString()?.trim().orEmpty()
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        if (existing == null) {
                            CollectionsHelper.createCollection(name, desc, selectedBadge)
                        } else {
                            CollectionsHelper.updateCollection(existing.id, name, desc, selectedBadge)
                        }
                    }
                    showToast(
                        if (existing == null) R.string.collections_created_toast
                        else R.string.collections_updated_toast,
                        Toast.LENGTH_SHORT
                    )
                    refreshCollections()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDeleteConfirmDialog(collection: UserCollection) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.collections_delete_confirm_title)
            .setMessage(ctx.getString(R.string.collections_delete_confirm_msg, collection.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        CollectionsHelper.deleteCollection(collection.id)
                    }
                    showToast(R.string.collections_deleted_toast, Toast.LENGTH_SHORT)
                    refreshCollections()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddTitlesDialog(collection: UserCollection) {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val allLibraryItems = withContext(Dispatchers.IO) {
                CollectionsHelper.getAllLibraryCandidateItems()
            }
            if (!isAdded) return@launch
            if (allLibraryItems.isEmpty()) {
                showToast(R.string.collections_no_library_titles, Toast.LENGTH_LONG)
                return@launch
            }

            val existingUrls = collection.items.map { it.url }.toMutableSet()
            val names = allLibraryItems.map { it.name }.toTypedArray()
            val checked = BooleanArray(allLibraryItems.size) { idx ->
                existingUrls.contains(allLibraryItems[idx].url)
            }

            AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
                .setTitle(collection.name)
                .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val selected = allLibraryItems.filterIndexed { idx, _ -> checked[idx] }
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            CollectionsHelper.setCollectionItems(collection.id, selected)
                        }
                        showToast(R.string.collections_updated_toast, Toast.LENGTH_SHORT)
                        refreshCollections()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun showRemoveItemDialog(collection: UserCollection, item: CollectionItem) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.collections_remove_item)
            .setMessage("${item.name} — ${collection.name}")
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        CollectionsHelper.removeItemFromCollection(collection.id, item.url)
                    }
                    refreshCollections()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private class CollectionsAdapter(
        private val onEdit: (UserCollection) -> Unit,
        private val onDelete: (UserCollection) -> Unit,
        private val onAddTitles: (UserCollection) -> Unit,
        private val onRandomPick: (UserCollection) -> Unit,
        private val onOpenItem: (CollectionItem) -> Unit,
        private val onRemoveItem: (UserCollection, CollectionItem) -> Unit,
    ) : RecyclerView.Adapter<CollectionsAdapter.CollectionViewHolder>() {

        private var items: List<UserCollection> = emptyList()

        fun submitList(newItems: List<UserCollection>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CollectionViewHolder {
            val binding = ItemCollectionCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return CollectionViewHolder(binding)
        }

        override fun onBindViewHolder(holder: CollectionViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class CollectionViewHolder(
            private val binding: ItemCollectionCardBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(collection: UserCollection) {
                val ctx = binding.root.context
                binding.collectionBadge.text = collection.badge
                binding.collectionName.text = collection.name

                val countLabel = if (collection.items.size == 1) {
                    ctx.getString(R.string.collections_item_count_one)
                } else {
                    ctx.getString(R.string.collections_item_count, collection.items.size)
                }
                binding.collectionMeta.text = if (collection.description.isNotBlank()) {
                    "$countLabel • ${collection.description}"
                } else {
                    countLabel
                }

                binding.collectionEditBtn.setOnClickListener { onEdit(collection) }
                binding.collectionDeleteBtn.setOnClickListener { onDelete(collection) }
                binding.collectionAddTitlesBtn.setOnClickListener { onAddTitles(collection) }
                binding.collectionRandomBtn.isEnabled = collection.items.isNotEmpty()
                binding.collectionRandomBtn.setOnClickListener { onRandomPick(collection) }

                val hasItems = collection.items.isNotEmpty()
                binding.collectionEmptyItems.isVisible = !hasItems
                binding.collectionPostersScroll.isVisible = hasItems

                binding.collectionPostersContainer.removeAllViews()
                if (hasItems) {
                    val inflater = LayoutInflater.from(ctx)
                    for (item in collection.items) {
                        val posterBinding = ItemCollectionPosterBinding.inflate(
                            inflater,
                            binding.collectionPostersContainer,
                            false
                        )
                        posterBinding.collectionPosterTitle.text = item.name
                        posterBinding.collectionPosterImage.loadImage(item.posterUrl)
                        posterBinding.root.setOnClickListener { onOpenItem(item) }
                        posterBinding.root.setOnLongClickListener {
                            onRemoveItem(collection, item)
                            true
                        }
                        binding.collectionPostersContainer.addView(posterBinding.root)
                    }
                }
            }
        }
    }
}
