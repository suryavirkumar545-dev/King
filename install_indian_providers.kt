            ioSafe {
                try {
                    val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@MainActivity)
                    if (!prefs.getBoolean("indian_providers_installed_v2", false)) {
                        val repoUrl = "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/CS.json"
                        val repos = com.lagradost.cloudstream3.plugins.RepositoryManager.getRepositories().toMutableList()
                        if (repos.none { it.url == repoUrl }) {
                            repos.add(com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData("Megix Repo(Hindi & English)", repoUrl))
                            com.lagradost.cloudstream3.utils.DataStore.setKey("REPOSITORIES", repos.toTypedArray())
                        }
                        
                        val pluginsToInstall = listOf(
                            Pair("VegaMovies", "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/VegaMovies.cs3"),
                            Pair("Bollyflix", "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/Bollyflix.cs3"),
                            Pair("CineStream", "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/CineStream.cs3"),
                            Pair("MoviesDrive", "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/MoviesDrive.cs3"),
                            Pair("Moviesmod", "https://raw.githubusercontent.com/SaurabhKaperwan/CSX/builds/Moviesmod.cs3")
                        )
                        
                        for (p in pluginsToInstall) {
                            com.lagradost.cloudstream3.plugins.PluginManager.downloadPlugin(
                                this@MainActivity,
                                p.second,
                                null,
                                p.first,
                                repoUrl,
                                true
                            )
                        }
                        prefs.edit().putBoolean("indian_providers_installed_v2", true).apply()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
