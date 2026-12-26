package com.akinachan.mipayhce.kit

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle

object KitModuleScanner {

    fun scanInstalledModules(context: Context): List<KitModuleInfo> {
        val pm = context.packageManager
        val intent = Intent(MiPayHCEKitConstants.ACTION_MODULE_SERVICE)
        val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_ALL
        val resolveInfos = pm.queryIntentServices(intent, flags)

        val result = ArrayList<KitModuleInfo>(resolveInfos.size)
        val seenKeys = HashSet<String>(resolveInfos.size)

        for (ri in resolveInfos) {
            val si = ri.serviceInfo ?: continue
            val packageName = si.packageName ?: continue
            val serviceName = si.name ?: continue
            val uniqueKey = "$packageName/$serviceName"
            if (!seenKeys.add(uniqueKey)) continue

            val metaData = si.metaData ?: continue
            if (!metaData.containsKey(MiPayHCEKitConstants.META_DATA_VERSION)) continue

            val apiVersion = readVersionMetaData(metaData, MiPayHCEKitConstants.META_DATA_VERSION)
            val isCompatible = KitProtocol.isVersionCompatible(apiVersion)

            val appName = try {
                pm.getApplicationLabel(si.applicationInfo).toString()
            } catch (_: Throwable) {
                packageName
            }
            val serviceLabel = try {
                si.loadLabel(pm)?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val metaName = readStringMetaData(pm, packageName, metaData, MiPayHCEKitConstants.META_DATA_NAME)
            val moduleName = metaName.ifBlank { serviceLabel.ifBlank { appName } }
            val description = readStringMetaData(pm, packageName, metaData, MiPayHCEKitConstants.META_DATA_DESCRIPTION)

            val hasStaticScope = metaData.containsKey(MiPayHCEKitConstants.META_DATA_STATIC_SCOPE)
            val hasRecommendedScope = metaData.containsKey(MiPayHCEKitConstants.META_DATA_RECOMMENDED_SCOPE)
            val scopeMode = when {
                hasStaticScope -> KitScopeMode.STATIC
                hasRecommendedScope -> KitScopeMode.RECOMMENDED
                else -> KitScopeMode.UNRESTRICTED
            }
            val declaredScopes = when (scopeMode) {
                KitScopeMode.STATIC -> readScopeEntries(
                    pm = pm,
                    packageName = packageName,
                    metaData = metaData,
                    key = MiPayHCEKitConstants.META_DATA_STATIC_SCOPE
                )
                KitScopeMode.RECOMMENDED -> readScopeEntries(
                    pm = pm,
                    packageName = packageName,
                    metaData = metaData,
                    key = MiPayHCEKitConstants.META_DATA_RECOMMENDED_SCOPE
                )
                KitScopeMode.UNRESTRICTED -> emptyList()
            }

            result.add(
                KitModuleInfo(
                    packageName = packageName,
                    serviceClassName = serviceName,
                    appName = appName,
                    moduleName = moduleName,
                    description = description,
                    apiVersion = apiVersion,
                    isCompatible = isCompatible,
                    scopeMode = scopeMode,
                    declaredScopes = declaredScopes
                )
            )
        }

        return result.sortedWith(
            compareBy<KitModuleInfo>(
                { !it.isCompatible },
                { it.moduleName.lowercase() },
                { it.packageName.lowercase() },
                { it.serviceClassName.lowercase() }
            )
        )
    }

    private fun readVersionMetaData(metaData: Bundle, key: String): Int? {
        return try {
            @Suppress("DEPRECATION")
            when (val raw = metaData.get(key)) {
                is Int -> raw
                is Number -> raw.toInt()
                is String -> raw.trim().toIntOrNull()
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readStringMetaData(
        pm: PackageManager,
        packageName: String,
        metaData: Bundle,
        key: String
    ): String {
        if (!metaData.containsKey(key)) return ""
        return try {
            @Suppress("DEPRECATION")
            when (val raw = metaData.get(key)) {
                is Int -> {
                    if (raw != 0) {
                        try {
                            pm.getResourcesForApplication(packageName).getString(raw)
                        } catch (_: Throwable) {
                            ""
                        }
                    } else {
                        ""
                    }
                }
                is CharSequence -> raw.toString()
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }.trim()
    }

    private fun readScopeEntries(
        pm: PackageManager,
        packageName: String,
        metaData: Bundle,
        key: String
    ): List<String> {
        if (!metaData.containsKey(key)) return emptyList()
        val resId = metaData.getInt(key, 0)
        if (resId != 0) {
            try {
                val resources = pm.getResourcesForApplication(packageName)
                val array = try {
                    resources.getStringArray(resId)
                } catch (_: Throwable) {
                    null
                }
                if (array != null) {
                    return KitScopeMatcher.parseEntries(array)
                }
                val str = try {
                    resources.getString(resId)
                } catch (_: Throwable) {
                    null
                }
                if (str != null) {
                    return KitScopeMatcher.parseRawEntries(str)
                }
            } catch (_: Throwable) {
                return emptyList()
            }
        }

        val rawValue = try {
            metaData.getString(key) ?: run {
                @Suppress("DEPRECATION")
                (metaData.get(key) as? CharSequence)?.toString()
            }
        } catch (_: Throwable) {
            null
        }
        return KitScopeMatcher.parseRawEntries(rawValue)
    }
}
