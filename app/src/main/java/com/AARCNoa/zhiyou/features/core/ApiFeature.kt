package com.AARCNoa.zhiyou.features.core

import com.AARCNoa.zhiyou.utils.TargetProcesses

abstract class ApiFeature : BaseFeature() {

    override fun startup() {
        if (!TargetProcesses.isInMain) return
        enable()
    }

    /**
     * 注册入口/首次调用前确保服务已启动。
     *
     * 惰性启动的 API 不在启动阶段实例化。依赖方真正用到它时（注册菜单项、添加监听器、
     * 发起一次网络请求）才在入口处调用这里 enable，避免「服务没启动，注册了却没有 hook」。
     *
     * 幂等；DexKit 适配期间 `enable()` 会自行推迟，由
     * [com.AARCNoa.zhiyou.features.core.FeaturesLoader] 在适配结束后统一补启动。
     */
    internal fun ensureStarted() {
        if (!TargetProcesses.isInMain) return
        if (isActive) return
        FeatureRuntime.register(this)
        enable()
        // 适配期间缓存还没就绪，enable() 会推迟；登记后在适配结束时统一解析并补启动。
        if (!isActive && FeaturesLoader.isResolving) {
            FeaturesLoader.onLazyStartDeferred(this)
        }
    }
}
