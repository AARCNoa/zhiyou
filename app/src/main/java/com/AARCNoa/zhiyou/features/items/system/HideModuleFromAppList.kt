package com.AARCNoa.zhiyou.features.items.system

import android.app.ApplicationPackageManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import dev.ujhhgtg.reflekt.reflekt
import com.AARCNoa.zhiyou.constants.PackageNames
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.features.core.SwitchFeature
import com.AARCNoa.zhiyou.utils.WeLogger

@Feature(name = "隐藏模块应用", categories = ["系统与隐私"], description = "在不影响模块功能的情况下防止微信查询模块安装状态 (实验性)")
object HideModuleFromAppList : SwitchFeature() {

    private const val TAG = "HideModuleFromAppList"

    /**
     * 统一防检测默认开启：模块包名对微信的包查询不可见。
     *
     * 这是“环境检测”链上的存在性入口，默认关闭等于把模块包名直接暴露给
     * PackageManager 查询；设置页入口走 ActivityProxy，不依赖这些查询。
     */
    override val defaultEnabled: Boolean = true

    override fun onEnable() {
        ApplicationPackageManager::class.reflekt().apply {
            firstMethod {
                name = "queryIntentActivities"
            }.hookAfter {
                @Suppress("UNCHECKED_CAST")
                val infos = result as MutableList<ResolveInfo>
                infos.removeAll { info ->
                    (info.activityInfo.packageName == PackageNames.MODULE).also {
                        if (it) WeLogger.i(TAG, "removed module from PackageManager::queryIntentActivities")
                    }
                }
            }

            methods {
                name = "getPackageInfo"
                parameters { it[0] == String::class.java }
            }.forEach {
                it.hookBefore {
                    val pkg = args[0] as String
                    if (pkg == PackageNames.MODULE) {
                        throwable = PackageManager.NameNotFoundException(pkg)
                        WeLogger.i(TAG, "thrown NameNotFoundException from PackageManager::getPackageInfo")
                    }
                }
            }

            methods {
                name = "getApplicationInfo"
                parameters { it[0] == String::class.java }
            }.forEach {
                it.hookBefore {
                    val pkg = args[0] as String
                    if (pkg == PackageNames.MODULE) {
                        throwable = PackageManager.NameNotFoundException(pkg)
                        WeLogger.i(TAG, "thrown NameNotFoundException from PackageManager::getApplicationInfo")
                    }
                }
            }

            // 列表型查询：getPackageInfo 抛异常不够，微信仍可能从全量列表里看到模块包名。
            methods {
                name = "getInstalledPackages"
                parameters { it.size == 1 && it[0] == Int::class.javaPrimitiveType }
            }.forEach {
                it.hookAfter {
                    @Suppress("UNCHECKED_CAST")
                    val list = result as? List<PackageInfo> ?: return@hookAfter
                    if (list.any { info -> info.packageName == PackageNames.MODULE }) {
                        result = list.filterNot { info -> info.packageName == PackageNames.MODULE }
                    }
                }
            }

            methods {
                name = "getInstalledApplications"
                parameters { it.size == 1 && it[0] == Int::class.javaPrimitiveType }
            }.forEach {
                it.hookAfter {
                    @Suppress("UNCHECKED_CAST")
                    val list = result as? List<ApplicationInfo> ?: return@hookAfter
                    if (list.any { info -> info.packageName == PackageNames.MODULE }) {
                        result = list.filterNot { info -> info.packageName == PackageNames.MODULE }
                    }
                }
            }

            methods {
                name = "getPackagesForUid"
                parameters { it.size == 1 && it[0] == Int::class.javaPrimitiveType }
            }.forEach {
                it.hookAfter {
                    @Suppress("UNCHECKED_CAST")
                    val packages = result as? Array<String> ?: return@hookAfter
                    if (packages.any { pkg -> pkg == PackageNames.MODULE }) {
                        result = packages.filterNot { pkg -> pkg == PackageNames.MODULE }.toTypedArray()
                    }
                }
            }
        }
    }
}
