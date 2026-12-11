package com.lagradost.cloudstream3.ui.settings

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentCustomWebsitesBinding
import com.lagradost.cloudstream3.databinding.ItemCustomWebsiteCardBinding
import com.lagradost.cloudstream3.providers.CustomWebsiteManager
import com.lagradost.cloudstream3.providers.CustomWebsiteType
import com.lagradost.cloudstream3.providers.UserCustomWebsite
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setUpToolbar
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.toPx

class CustomWebsitesFragment : BaseFragment<FragmentCustomWebsitesBinding>(
    BindingCreator.Inflate(FragmentCustomWebsitesBinding::inflate)
) {
    private var adapter: CustomWebsitesAdapter? = null

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    override fun onBindingCreated(binding: FragmentCustomWebsitesBinding) {
        setUpToolbar(R.string.custom_websites_title)

        adapter = CustomWebsitesAdapter(
            onOpen = { site -> openCustomWebsiteOnHome(site) },
            onOpenBrowser = { site -> openCustomWebsiteInBrowser(site) },
            onEdit = { site -> showAddOrEditDialog(site) },
            onDelete = { site -> showDeleteConfirmDialog(site) }
        )
        binding.customWebsitesRecycler.adapter = adapter

        binding.customWebsitesAddFab.setOnClickListener {
            showAddOrEditDialog(existing = null)
        }

        refreshList()
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    override fun onDestroyView() {
        adapter = null
        super.onDestroyView()
    }

    private fun refreshList() {
        val currentBinding = binding ?: return
        val sites = CustomWebsiteManager.getWebsites()
        adapter?.submitList(sites)
        currentBinding.customWebsitesEmptyState.isVisible = sites.isEmpty()
        currentBinding.customWebsitesRecycler.isVisible = sites.isNotEmpty()
    }

    private fun openCustomWebsiteOnHome(site: UserCustomWebsite) {
        CustomWebsiteManager.syncProvidersToApiHolder(notifyListeners = false)
        DataStoreHelper.currentHomePage = site.name
        MainActivity.reloadHomeEvent.invoke(true)
        showToast(getString(R.string.custom_websites_activated_home, site.name), Toast.LENGTH_SHORT)
        findNavController().navigate(R.id.navigation_home)
    }

    private fun openCustomWebsiteInBrowser(site: UserCustomWebsite) {
        activity?.navigate(
            R.id.navigation_custom_web_browser,
            CustomWebBrowserFragment.newInstance(site.name, site.url)
        )
    }

    private fun showAddOrEditDialog(existing: UserCustomWebsite?) {
        val ctx = context ?: return
        var selectedType = existing?.type ?: CustomWebsiteType.WEB_BOOKMARK
        var userTouchedType = existing != null

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.toPx, 16.toPx, 24.toPx, 8.toPx)
        }

        val nameInput = EditText(ctx).apply {
            hint = ctx.getString(R.string.custom_websites_name_hint)
            setText(existing?.name.orEmpty())
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }

        val urlInput = EditText(ctx).apply {
            hint = ctx.getString(R.string.custom_websites_url_hint)
            setText(existing?.url.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }

        val typeLabel = TextView(ctx).apply {
            text = ctx.getString(R.string.custom_websites_type_label)
            setPadding(0, 14.toPx, 0, 6.toPx)
        }

        val chipGroup = ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }

        val typeOptions = listOf(
            CustomWebsiteType.WEB_BOOKMARK to ctx.getString(R.string.custom_websites_type_web),
            CustomWebsiteType.M3U_PLAYLIST to ctx.getString(R.string.custom_websites_type_m3u),
            CustomWebsiteType.RSS_MEDIA_FEED to ctx.getString(R.string.custom_websites_type_rss),
        )

        val chipsByType = mutableMapOf<CustomWebsiteType, Chip>()
        for ((type, label) in typeOptions) {
            val chip = Chip(ctx).apply {
                text = label
                isCheckable = true
                isChecked = type == selectedType
                setOnClickListener {
                    userTouchedType = true
                    selectedType = type
                }
            }
            chipsByType[type] = chip
            chipGroup.addView(chip)
        }

        val helperText = TextView(ctx).apply {
            text = ctx.getString(R.string.custom_websites_type_helper)
            textSize = 12f
            alpha = 0.75f
            setPadding(0, 8.toPx, 0, 0)
        }

        urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!userTouchedType && !s.isNullOrBlank()) {
                    val inferred = CustomWebsiteManager.inferTypeFromUrl(s.toString())
                    if (inferred != selectedType) {
                        selectedType = inferred
                        chipsByType[inferred]?.isChecked = true
                    }
                }
            }
        })

        container.addView(nameInput)
        container.addView(urlInput)
        container.addView(typeLabel)
        container.addView(chipGroup)
        container.addView(helperText)

        val dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(
                if (existing == null) R.string.custom_websites_add_title
                else R.string.custom_websites_edit_title
            )
            .setView(container)
            .setPositiveButton(R.string.sort_save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val result = CustomWebsiteManager.addOrUpdateWebsite(
                    name = nameInput.text?.toString().orEmpty(),
                    url = urlInput.text?.toString().orEmpty(),
                    type = selectedType,
                    existingId = existing?.id
                )
                result.onSuccess { saved ->
                    dialog.dismiss()
                    refreshList()
                    showToast(
                        getString(R.string.custom_websites_saved_source_toast, saved.name),
                        Toast.LENGTH_SHORT
                    )
                }.onFailure { err ->
                    showToast(err.message ?: getString(R.string.error_invalid_url), Toast.LENGTH_SHORT)
                }
            }
        }
        dialog.show()
    }

    private fun showDeleteConfirmDialog(site: UserCustomWebsite) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.custom_websites_delete_title)
            .setMessage(getString(R.string.custom_websites_delete_confirm, site.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                CustomWebsiteManager.deleteWebsite(site.id)
                refreshList()
                showToast(getString(R.string.custom_websites_deleted_toast, site.name), Toast.LENGTH_SHORT)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private class CustomWebsitesAdapter(
        private val onOpen: (UserCustomWebsite) -> Unit,
        private val onOpenBrowser: (UserCustomWebsite) -> Unit,
        private val onEdit: (UserCustomWebsite) -> Unit,
        private val onDelete: (UserCustomWebsite) -> Unit,
    ) : RecyclerView.Adapter<CustomWebsitesAdapter.SiteViewHolder>() {

        private val items = mutableListOf<UserCustomWebsite>()

        fun submitList(newItems: List<UserCustomWebsite>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SiteViewHolder {
            val binding = ItemCustomWebsiteCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return SiteViewHolder(binding)
        }

        override fun onBindViewHolder(holder: SiteViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class SiteViewHolder(
            private val binding: ItemCustomWebsiteCardBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(site: UserCustomWebsite) {
                val ctx = binding.root.context
                binding.customSiteName.text = site.name
                binding.customSiteUrl.text = site.url

                when (site.type) {
                    CustomWebsiteType.WEB_BOOKMARK -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_web)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_public_24)
                        binding.customSiteOpenBtn.text = ctx.getString(R.string.custom_websites_open_home)
                        binding.customSiteBrowserBtn.isVisible = true
                    }
                    CustomWebsiteType.M3U_PLAYLIST -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_m3u)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_playlist_play_24)
                        binding.customSiteOpenBtn.text = ctx.getString(R.string.custom_websites_open_home)
                        binding.customSiteBrowserBtn.isVisible = false
                    }
                    CustomWebsiteType.RSS_MEDIA_FEED -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_rss)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_ondemand_video_24)
                        binding.customSiteOpenBtn.text = ctx.getString(R.string.custom_websites_open_home)
                        binding.customSiteBrowserBtn.isVisible = false
                    }
                }

                binding.root.setOnClickListener { onOpen(site) }
                binding.customSiteOpenBtn.setOnClickListener { onOpen(site) }
                binding.customSiteBrowserBtn.setOnClickListener { onOpenBrowser(site) }
                binding.customSiteEditBtn.setOnClickListener { onEdit(site) }
                binding.customSiteDeleteBtn.setOnClickListener { onDelete(site) }
            }
        }
    }
}
