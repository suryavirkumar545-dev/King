package com.lagradost.cloudstream3.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.DialogCustomWebsiteEditorBinding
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class CustomWebsitesFragment : BaseFragment<FragmentCustomWebsitesBinding>(
    BindingCreator.Inflate(FragmentCustomWebsitesBinding::inflate)
) {
    private enum class SiteFilter { ALL, PINNED, WEB, M3U, RSS }

    private var adapter: CustomWebsitesAdapter? = null
    private var activeFilter: SiteFilter = SiteFilter.ALL
    private var searchQuery: String = ""
    private val testingIds = HashSet<String>()
    private var isTestingAll: Boolean = false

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
            isTesting = { id -> id in testingIds },
            onOpen = { site -> openCustomWebsiteOnHome(site) },
            onTest = { site -> testSingleWebsite(site, showPreviewDialog = true) },
            onTogglePin = { site -> togglePinWebsite(site) },
            onToggleEnabled = { site -> toggleEnableWebsite(site) },
            onOpenBrowser = { site -> openCustomWebsiteInBrowser(site) },
            onEdit = { site -> showAddOrEditDialog(site) },
            onDelete = { site -> showDeleteConfirmDialog(site) }
        )
        binding.customWebsitesRecycler.adapter = adapter

        binding.customWebsitesAddFab.setOnClickListener {
            showAddOrEditDialog(existing = null)
        }

        binding.customWebsitesTestAllBtn.setOnClickListener {
            testAllWebsites()
        }

        binding.customWebsitesExportBtn.setOnClickListener {
            exportBackup()
        }

        binding.customWebsitesImportBtn.setOnClickListener {
            showImportBackupDialog()
        }

        binding.customWebsitesSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty().trim()
                binding.customWebsitesSearchClear.isVisible = searchQuery.isNotEmpty()
                refreshList()
            }
        })

        binding.customWebsitesSearchClear.setOnClickListener {
            binding.customWebsitesSearchInput.setText("")
        }

        binding.customWebsitesFilterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.filter_chip_all
            activeFilter = when (checkedId) {
                R.id.filter_chip_pinned -> SiteFilter.PINNED
                R.id.filter_chip_web -> SiteFilter.WEB
                R.id.filter_chip_m3u -> SiteFilter.M3U
                R.id.filter_chip_rss -> SiteFilter.RSS
                else -> SiteFilter.ALL
            }
            refreshList()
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
        val allSites = CustomWebsiteManager.getSortedWebsites()
        val activeCount = allSites.count { it.isEnabled }
        currentBinding.customWebsitesActiveCountPill.text =
            getString(R.string.custom_websites_active_count_fmt, activeCount, allSites.size)

        val filtered = allSites.filter { site ->
            val matchesFilter = when (activeFilter) {
                SiteFilter.ALL -> true
                SiteFilter.PINNED -> site.isPinned
                SiteFilter.WEB -> site.type == CustomWebsiteType.WEB_BOOKMARK
                SiteFilter.M3U -> site.type == CustomWebsiteType.M3U_PLAYLIST
                SiteFilter.RSS -> site.type == CustomWebsiteType.RSS_MEDIA_FEED
            }
            val matchesSearch = if (searchQuery.isBlank()) {
                true
            } else {
                val needle = searchQuery.lowercase(Locale.ROOT)
                site.name.lowercase(Locale.ROOT).contains(needle) ||
                    site.url.lowercase(Locale.ROOT).contains(needle)
            }
            matchesFilter && matchesSearch
        }

        adapter?.submitList(filtered)
        val hasResults = filtered.isNotEmpty()
        currentBinding.customWebsitesRecycler.isVisible = hasResults
        currentBinding.customWebsitesEmptyState.isVisible = !hasResults

        if (!hasResults) {
            if (allSites.isEmpty()) {
                currentBinding.customWebsitesEmptyTitleView.setText(R.string.custom_websites_empty_title)
                currentBinding.customWebsitesEmptyDescView.setText(R.string.custom_websites_empty_desc)
            } else {
                currentBinding.customWebsitesEmptyTitleView.setText(R.string.custom_websites_no_match_title)
                currentBinding.customWebsitesEmptyDescView.setText(R.string.custom_websites_no_match_desc)
            }
        }
    }

    private fun openCustomWebsiteOnHome(site: UserCustomWebsite) {
        if (!site.isEnabled) {
            showToast(getString(R.string.custom_websites_enable_first_toast, site.name), Toast.LENGTH_SHORT)
            return
        }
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

    private fun togglePinWebsite(site: UserCustomWebsite) {
        val updated = CustomWebsiteManager.togglePinned(site.id) ?: return
        refreshList()
        val msgRes = if (updated.isPinned) R.string.custom_websites_pinned_toast else R.string.custom_websites_unpinned_toast
        showToast(getString(msgRes, updated.name), Toast.LENGTH_SHORT)
    }

    private fun toggleEnableWebsite(site: UserCustomWebsite) {
        val updated = CustomWebsiteManager.toggleEnabled(site.id) ?: return
        refreshList()
        val msgRes = if (updated.isEnabled) R.string.custom_websites_enabled_toast else R.string.custom_websites_disabled_toast
        showToast(getString(msgRes, updated.name), Toast.LENGTH_SHORT)
    }

    private fun testSingleWebsite(site: UserCustomWebsite, showPreviewDialog: Boolean) {
        if (!testingIds.add(site.id)) return
        refreshList()
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                CustomWebsiteManager.testWebsiteHealth(site)
            }
            testingIds.remove(site.id)
            refreshList()

            if (!isAdded) return@launch
            if (showPreviewDialog) {
                val ctx = context ?: return@launch
                val previewLines = buildString {
                    append(if (result.success) "Status: Online\n" else "Status: Needs Attention\n")
                    append("Result: ${result.message}\n")
                    if (result.sampleTitles.isNotEmpty()) {
                        append("\nSample Fetched Content:\n")
                        result.sampleTitles.forEachIndexed { idx, title ->
                            append("${idx + 1}. $title\n")
                        }
                    }
                }.trim()

                val builder = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
                    .setTitle(getString(R.string.custom_websites_scan_result_title, site.name))
                    .setMessage(previewLines)
                    .setNegativeButton(android.R.string.ok, null)
                if (result.success && site.isEnabled) {
                    builder.setPositiveButton(R.string.custom_websites_open_home) { _, _ ->
                        openCustomWebsiteOnHome(site)
                    }
                }
                builder.show()
            }
        }
    }

    private fun testAllWebsites() {
        if (isTestingAll) return
        val sites = CustomWebsiteManager.getSortedWebsites().filter { it.isEnabled }
        if (sites.isEmpty()) {
            showToast(getString(R.string.custom_websites_export_empty), Toast.LENGTH_SHORT)
            return
        }
        isTestingAll = true
        binding?.customWebsitesTestAllBtn?.isEnabled = false
        binding?.customWebsitesTestAllBtn?.setText(R.string.custom_websites_testing)

        viewLifecycleOwner.lifecycleScope.launch {
            var onlineCount = 0
            for (site in sites) {
                testingIds.add(site.id)
                refreshList()
                val res = withContext(Dispatchers.IO) {
                    CustomWebsiteManager.testWebsiteHealth(site)
                }
                if (res.success) onlineCount++
                testingIds.remove(site.id)
                refreshList()
            }
            isTestingAll = false
            binding?.customWebsitesTestAllBtn?.isEnabled = true
            binding?.customWebsitesTestAllBtn?.setText(R.string.custom_websites_test_all)
            if (isAdded) {
                showToast(
                    getString(R.string.custom_websites_test_all_done, sites.size, onlineCount),
                    Toast.LENGTH_SHORT
                )
            }
        }
    }

    private fun exportBackup() {
        val ctx = context ?: return
        val sites = CustomWebsiteManager.getWebsites()
        if (sites.isEmpty()) {
            showToast(getString(R.string.custom_websites_export_empty), Toast.LENGTH_SHORT)
            return
        }
        val json = CustomWebsiteManager.exportWebsitesToJson()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("CustomWebsitesBackup", json))
        showToast(getString(R.string.custom_websites_export_copied, sites.size), Toast.LENGTH_SHORT)

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.custom_websites_export_share_title))
            putExtra(Intent.EXTRA_TEXT, json)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.custom_websites_export_share_title)))
        }
    }

    private fun showImportBackupDialog() {
        val ctx = context ?: return
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.toPx, 12.toPx, 20.toPx, 8.toPx)
        }
        val input = EditText(ctx).apply {
            hint = getString(R.string.custom_websites_import_hint)
            minLines = 5
            maxLines = 10
        }
        container.addView(input)

        val dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(R.string.custom_websites_import_title)
            .setView(container)
            .setNeutralButton(R.string.custom_websites_import_paste, null)
            .setPositiveButton(R.string.custom_websites_import, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val clip = readClipboardText(ctx)
                if (clip.isNullOrBlank()) {
                    showToast(getString(R.string.custom_websites_clipboard_empty), Toast.LENGTH_SHORT)
                } else {
                    input.setText(clip)
                    input.setSelection(clip.length)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val res = CustomWebsiteManager.importWebsitesFromJson(input.text?.toString().orEmpty())
                res.onSuccess { count ->
                    dialog.dismiss()
                    refreshList()
                    val msg = if (count > 0) {
                        getString(R.string.custom_websites_import_success, count)
                    } else {
                        getString(R.string.custom_websites_import_none)
                    }
                    showToast(msg, Toast.LENGTH_SHORT)
                }.onFailure { err ->
                    showToast(err.message ?: getString(R.string.error_invalid_url), Toast.LENGTH_SHORT)
                }
            }
        }
        dialog.show()
    }

    private fun readClipboardText(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()
    }

    private fun showAddOrEditDialog(existing: UserCustomWebsite?) {
        val ctx = context ?: return
        val editorBinding = DialogCustomWebsiteEditorBinding.inflate(LayoutInflater.from(ctx))

        var selectedType = existing?.type ?: CustomWebsiteType.WEB_BOOKMARK
        var selectedLang = existing?.language?.ifBlank { "en" } ?: "en"
        var userTouchedType = existing != null
        var userTouchedName = existing != null

        editorBinding.editorNameInput.setText(existing?.name.orEmpty())
        editorBinding.editorUrlInput.setText(existing?.url.orEmpty())
        editorBinding.editorSearchUrlInput.setText(existing?.customSearchUrl.orEmpty())
        editorBinding.editorCookieInput.setText(existing?.customCookie.orEmpty())
        editorBinding.editorUaInput.setText(existing?.customUserAgent.orEmpty())

        when (selectedType) {
            CustomWebsiteType.WEB_BOOKMARK -> editorBinding.editorTypeWeb.isChecked = true
            CustomWebsiteType.M3U_PLAYLIST -> editorBinding.editorTypeM3u.isChecked = true
            CustomWebsiteType.RSS_MEDIA_FEED -> editorBinding.editorTypeRss.isChecked = true
        }

        when (selectedLang.lowercase(Locale.ROOT)) {
            "hi" -> editorBinding.editorLangHi.isChecked = true
            "multi" -> editorBinding.editorLangMulti.isChecked = true
            else -> editorBinding.editorLangEn.isChecked = true
        }

        val hasAdvancedPreset = !existing?.customSearchUrl.isNullOrBlank() ||
            !existing?.customCookie.isNullOrBlank() ||
            !existing?.customUserAgent.isNullOrBlank()
        editorBinding.editorAdvancedContainer.isVisible = hasAdvancedPreset
        editorBinding.editorAdvancedToggle.setText(
            if (hasAdvancedPreset) R.string.custom_websites_advanced_hide else R.string.custom_websites_advanced_show
        )

        editorBinding.editorAdvancedToggle.setOnClickListener {
            val show = !editorBinding.editorAdvancedContainer.isVisible
            editorBinding.editorAdvancedContainer.isVisible = show
            editorBinding.editorAdvancedToggle.setText(
                if (show) R.string.custom_websites_advanced_hide else R.string.custom_websites_advanced_show
            )
        }

        editorBinding.editorTypeWeb.setOnClickListener {
            userTouchedType = true
            selectedType = CustomWebsiteType.WEB_BOOKMARK
        }
        editorBinding.editorTypeM3u.setOnClickListener {
            userTouchedType = true
            selectedType = CustomWebsiteType.M3U_PLAYLIST
        }
        editorBinding.editorTypeRss.setOnClickListener {
            userTouchedType = true
            selectedType = CustomWebsiteType.RSS_MEDIA_FEED
        }

        editorBinding.editorLangEn.setOnClickListener { selectedLang = "en" }
        editorBinding.editorLangHi.setOnClickListener { selectedLang = "hi" }
        editorBinding.editorLangMulti.setOnClickListener { selectedLang = "multi" }

        editorBinding.editorNameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (editorBinding.editorNameInput.hasFocus() && !s.isNullOrBlank()) {
                    userTouchedName = true
                }
            }
        })

        editorBinding.editorUrlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString().orEmpty().trim()
                if (raw.isBlank()) return
                if (!userTouchedType) {
                    val inferred = CustomWebsiteManager.inferTypeFromUrl(raw)
                    if (inferred != selectedType) {
                        selectedType = inferred
                        when (inferred) {
                            CustomWebsiteType.WEB_BOOKMARK -> editorBinding.editorTypeWeb.isChecked = true
                            CustomWebsiteType.M3U_PLAYLIST -> editorBinding.editorTypeM3u.isChecked = true
                            CustomWebsiteType.RSS_MEDIA_FEED -> editorBinding.editorTypeRss.isChecked = true
                        }
                    }
                }
                if (!userTouchedName && editorBinding.editorNameInput.text.isNullOrBlank()) {
                    val suggested = CustomWebsiteManager.suggestNameFromUrl(raw)
                    if (suggested.isNotBlank()) {
                        editorBinding.editorNameInput.setText(suggested)
                    }
                }
            }
        })

        editorBinding.editorPasteClipboardBtn.setOnClickListener {
            val clip = readClipboardText(ctx)
            if (clip.isNullOrBlank() || (!clip.contains(".") && !clip.startsWith("http", true))) {
                showToast(getString(R.string.custom_websites_clipboard_empty), Toast.LENGTH_SHORT)
                return@setOnClickListener
            }
            editorBinding.editorUrlInput.setText(clip)
            if (!userTouchedName || editorBinding.editorNameInput.text.isNullOrBlank()) {
                val suggested = CustomWebsiteManager.suggestNameFromUrl(clip)
                if (suggested.isNotBlank()) {
                    editorBinding.editorNameInput.setText(suggested)
                }
            }
            showToast(getString(R.string.custom_websites_clipboard_pasted), Toast.LENGTH_SHORT)
        }

        val dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(
                if (existing == null) R.string.custom_websites_add_title
                else R.string.custom_websites_edit_title
            )
            .setView(editorBinding.root)
            .setPositiveButton(R.string.sort_save, null)
            .setNeutralButton(R.string.custom_websites_save_and_open, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        fun persistEntry(openAfterSave: Boolean) {
            val rawUrl = editorBinding.editorUrlInput.text?.toString().orEmpty()
            val enteredName = editorBinding.editorNameInput.text?.toString().orEmpty().trim()
                .ifBlank { CustomWebsiteManager.suggestNameFromUrl(rawUrl) }

            val result = CustomWebsiteManager.addOrUpdateWebsite(
                name = enteredName,
                url = rawUrl,
                type = selectedType,
                existingId = existing?.id,
                language = selectedLang,
                customUserAgent = editorBinding.editorUaInput.text?.toString().orEmpty(),
                customCookie = editorBinding.editorCookieInput.text?.toString().orEmpty(),
                customSearchUrl = editorBinding.editorSearchUrlInput.text?.toString().orEmpty()
            )
            result.onSuccess { saved ->
                dialog.dismiss()
                refreshList()
                if (openAfterSave && saved.isEnabled) {
                    openCustomWebsiteOnHome(saved)
                } else {
                    showToast(
                        getString(R.string.custom_websites_saved_source_toast, saved.name),
                        Toast.LENGTH_SHORT
                    )
                    // Run silent health scan right after adding so the card immediately shows live fetched title count!
                    testSingleWebsite(saved, showPreviewDialog = false)
                }
            }.onFailure { err ->
                showToast(err.message ?: getString(R.string.error_invalid_url), Toast.LENGTH_SHORT)
            }
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                persistEntry(openAfterSave = false)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                persistEntry(openAfterSave = true)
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
        private val isTesting: (String) -> Boolean,
        private val onOpen: (UserCustomWebsite) -> Unit,
        private val onTest: (UserCustomWebsite) -> Unit,
        private val onTogglePin: (UserCustomWebsite) -> Unit,
        private val onToggleEnabled: (UserCustomWebsite) -> Unit,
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
                val scanning = isTesting(site.id)

                binding.customSiteName.text = site.name
                binding.customSiteUrl.text = CustomWebsiteManager.extractHostDisplay(site.url)
                binding.customSiteCardRoot.alpha = if (site.isEnabled) 1.0f else 0.58f

                // Pin Star State (gold when pinned)
                binding.customSitePinBtn.setImageResource(
                    if (site.isPinned) R.drawable.ic_baseline_star_24 else R.drawable.ic_baseline_star_border_24
                )
                binding.customSitePinBtn.setColorFilter(
                    if (site.isPinned) Color.parseColor("#F5B82E") else Color.parseColor("#9CA3AF")
                )

                // Active Source Toggle Switch (detach listener first to avoid recycling loops)
                binding.customSiteEnabledSwitch.setOnCheckedChangeListener(null)
                binding.customSiteEnabledSwitch.isChecked = site.isEnabled
                binding.customSiteEnabledSwitch.setOnCheckedChangeListener { _, _ ->
                    onToggleEnabled(site)
                }

                // Type Badge & Icon
                when (site.type) {
                    CustomWebsiteType.WEB_BOOKMARK -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_web)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_public_24)
                        binding.customSiteBrowserBtn.isVisible = true
                    }
                    CustomWebsiteType.M3U_PLAYLIST -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_m3u)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_playlist_play_24)
                        binding.customSiteBrowserBtn.isVisible = false
                    }
                    CustomWebsiteType.RSS_MEDIA_FEED -> {
                        binding.customSiteTypeBadge.text = ctx.getString(R.string.custom_websites_badge_rss)
                        binding.customSiteTypeIcon.setImageResource(R.drawable.ic_baseline_ondemand_video_24)
                        binding.customSiteBrowserBtn.isVisible = false
                    }
                }

                // Language Badge
                binding.customSiteLangBadge.text = site.language.ifBlank { "en" }.uppercase(Locale.ROOT)

                // Live Health / Status Pill
                when {
                    !site.isEnabled -> {
                        binding.customSiteHealthBadge.text = ctx.getString(R.string.custom_websites_paused_status)
                        binding.customSiteHealthBadge.setBackgroundResource(R.drawable.bg_custom_site_badge_neutral)
                        binding.customSiteHealthBadge.setTextColor(Color.parseColor("#9CA3AF"))
                    }
                    scanning -> {
                        binding.customSiteHealthBadge.text = ctx.getString(R.string.custom_websites_testing)
                        binding.customSiteHealthBadge.setBackgroundResource(R.drawable.bg_custom_site_badge_neutral)
                        binding.customSiteHealthBadge.setTextColor(Color.parseColor("#F5B82E"))
                    }
                    site.lastTestedAt > 0L && site.lastItemCount > 0 -> {
                        binding.customSiteHealthBadge.text = "Online • ${site.lastStatusMessage}"
                        binding.customSiteHealthBadge.setBackgroundResource(R.drawable.bg_custom_site_badge_online)
                        binding.customSiteHealthBadge.setTextColor(Color.parseColor("#34D399"))
                    }
                    site.lastTestedAt > 0L -> {
                        binding.customSiteHealthBadge.text = site.lastStatusMessage.ifBlank { "0 titles parsed" }
                        binding.customSiteHealthBadge.setBackgroundResource(R.drawable.bg_custom_site_badge_neutral)
                        binding.customSiteHealthBadge.setTextColor(Color.parseColor("#F59E0B"))
                    }
                    else -> {
                        binding.customSiteHealthBadge.text = ctx.getString(R.string.custom_websites_not_tested)
                        binding.customSiteHealthBadge.setBackgroundResource(R.drawable.bg_custom_site_badge_neutral)
                        binding.customSiteHealthBadge.setTextColor(Color.parseColor("#9CA3AF"))
                    }
                }

                binding.customSiteTestBtn.isEnabled = !scanning
                binding.customSiteTestBtn.setText(
                    if (scanning) R.string.custom_websites_testing else R.string.custom_websites_test_scan
                )

                binding.root.setOnClickListener { onOpen(site) }
                binding.customSiteOpenBtn.setOnClickListener { onOpen(site) }
                binding.customSiteTestBtn.setOnClickListener { onTest(site) }
                binding.customSitePinBtn.setOnClickListener { onTogglePin(site) }
                binding.customSiteBrowserBtn.setOnClickListener { onOpenBrowser(site) }
                binding.customSiteEditBtn.setOnClickListener { onEdit(site) }
                binding.customSiteDeleteBtn.setOnClickListener { onDelete(site) }
            }
        }
    }
}
