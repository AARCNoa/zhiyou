package com.AARCNoa.zhiyou.features

import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.writeTo

private const val PACKAGE_NAME = "com.AARCNoa.zhiyou"
private const val HOOKS_CORE_PACKAGE = "$PACKAGE_NAME.features.core"
private const val BASE_HOOK_ITEM = "BaseFeature"

class FeaturesKspProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        return FeaturesScanner(environment.codeGenerator, environment.logger)
    }
}

/** 构建期就能确定的功能类型；与运行期 `FeatureKind` 一一对应。 */
private enum class Kind { API, SWITCH, CLICKABLE, OTHER }

private data class FeatureInfo(
    val typeName: ClassName,
    val name: String,
    val categories: List<String>,
    val description: String,
    val kind: Kind,
    val builtIn: Boolean,
    val hidden: Boolean,
    val nonMainProcess: Boolean,
    /** SwitchFeature / ClickableFeature：启动排序与旧实现保持一致。 */
    val isSwitch: Boolean,
)

class FeaturesScanner(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger,
) : SymbolProcessor {

    // Guard against being called multiple times (KSP can call process() more than once)
    private var generated = false

    @OptIn(KspExperimental::class)
    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (generated) return emptyList()
        generated = true

        val symbols = resolver
            .getSymbolsWithAnnotation("$HOOKS_CORE_PACKAGE.Feature")
            .filterIsInstance<KSClassDeclaration>()
            .toList()

        if (symbols.isEmpty()) return emptyList()

        // Validate: every annotated symbol must be an `object`
        symbols.forEach { symbol ->
            if (symbol.classKind != com.google.devtools.ksp.symbol.ClassKind.OBJECT) {
                logger.error(
                    "${symbol.qualifiedName?.asString()} is annotated with @Feature but is not an `object`. " +
                            "Only Kotlin objects are supported.",
                    symbol
                )
            }
        }

        val infos = symbols.mapNotNull { symbol ->
            runCatching { symbol.toInfo() }
                .onFailure {
                    logger.error(
                        "failed to read @Feature metadata for ${symbol.qualifiedName?.asString()}: ${it.message}",
                        symbol
                    )
                }
                .getOrNull()
        }

        // 与旧实现保持完全一致的顺序：SwitchFeature（含 ClickableFeature）在前，其余在后，
        // 同类按 name 字典序。启动顺序影响 hook 安装顺序，不能在优化里悄悄改掉。
        val sorted = infos.sortedWith(
            compareBy<FeatureInfo>({ if (it.isSwitch) 0 else 1 }, { it.name })
        )

        val baseFeatureClass = ClassName(HOOKS_CORE_PACKAGE, BASE_HOOK_ITEM)
        val featureMetaClass = ClassName(HOOKS_CORE_PACKAGE, "FeatureMeta")
        val featureKindClass = ClassName(HOOKS_CORE_PACKAGE, "FeatureKind")
        val listOfBase = ClassName("kotlin.collections", "List").parameterizedBy(baseFeatureClass)
        val listOfMeta = ClassName("kotlin.collections", "List").parameterizedBy(featureMetaClass)

        // 构建期元数据：只包含字符串/布尔/枚举与工厂 lambda。
        // 刻意不写 `Foo::class.java`——那会在启动读取元数据时把 290 个功能类全部加载一遍。
        val metaInitializer = CodeBlock.builder().apply {
            addStatement("listOf(")
            indent()
            for (info in sorted) {
                val categories = CodeBlock.builder().apply {
                    add("listOf(")
                    info.categories.forEachIndexed { index, category ->
                        if (index > 0) add(", ")
                        add("%S", category)
                    }
                    add(")")
                }.build()

                addStatement(
                    "FeatureMeta(" +
                        "name = %S, categories = %L, description = %S, kind = %T.%L, " +
                        "builtIn = %L, hidden = %L, nonMainProcess = %L, className = %S" +
                        ") { %T.apply·{ name·=·%S; categories·=·%L; description·=·%S } },",
                    info.name,
                    categories,
                    info.description,
                    featureKindClass,
                    info.kind.name,
                    info.builtIn,
                    info.hidden,
                    info.nonMainProcess,
                    info.typeName.canonicalName,
                    info.typeName,
                    info.name,
                    categories,
                    info.description,
                )
            }
            unindent()
            add(")")
        }.build()

        val metaProperty = PropertySpec.builder("ALL_META", listOfMeta).initializer(metaInitializer).build()

        // 兼容入口：真正需要「全部实例」的只有设置页、热重载和诊断页。
        // 启动路径改用 ALL_META 后，普通冷启动不会再触发这里。
        val allHookItemsProperty = PropertySpec.builder("ALL_HOOK_ITEMS", listOfBase)
            .delegate(CodeBlock.of("lazy { ALL_META.map { FeatureRuntime.instanceOf(it) } }"))
            .build()

        val objectSpec = TypeSpec.objectBuilder("FeaturesProvider")
            .addProperty(metaProperty)
            .addProperty(allHookItemsProperty)
            .addKdoc(
                "Auto-generated by [${PACKAGE_NAME}.features.FeaturesScanner]. Do not edit manually.\n" +
                        "Contains metadata for all classes annotated with [%T].\n",
                ClassName(HOOKS_CORE_PACKAGE, "Feature"),
            )
            .build()

        val dependencies = Dependencies(
            aggregating = true,
            *symbols.map { it.containingFile!! }.toTypedArray()
        )

        FileSpec.builder(HOOKS_CORE_PACKAGE, "FeaturesProvider")
            .addType(objectSpec)
            .build()
            .writeTo(codeGenerator, dependencies)

        return emptyList()
    }

    @OptIn(KspExperimental::class)
    private fun KSClassDeclaration.toInfo(): FeatureInfo {
        val annotation = annotations.first { it.shortName.asString() == "Feature" }
        val name = (annotation.arguments.find { it.name?.asString() == "name" } ?: annotation.arguments[0])
            .value as String
        val categories = ((annotation.arguments.find { it.name?.asString() == "categories" }
            ?: annotation.arguments[1]).value as List<*>).filterIsNotNullStrings()
        val description = (annotation.arguments.find { it.name?.asString() == "description" }
            ?: annotation.arguments.getOrNull(2))?.value as? String ?: ""

        val superTypes = getAllSuperTypes()
            .mapNotNull { it.declaration.qualifiedName?.asString() }
            .toSet()
        val isApi = superTypes.contains("$HOOKS_CORE_PACKAGE.ApiFeature")
        val isClickable = superTypes.contains("$HOOKS_CORE_PACKAGE.ClickableFeature")
        val isSwitch = superTypes.contains("$HOOKS_CORE_PACKAGE.SwitchFeature")

        val kind = when {
            isClickable -> Kind.CLICKABLE
            isSwitch -> Kind.SWITCH
            isApi -> Kind.API
            else -> Kind.OTHER
        }

        // 这些属性都是「声明了覆盖 = true」的语义：项目内 hidden / isBuiltIn / targetProcessMask
        // 的所有覆盖都分别是 true / true / 非主进程掩码。KSP 拿不到 getter 体，
        // 因此按「是否声明」判断；新增覆盖时不要写 false 的同名覆盖（没有意义，还会误判）。
        // runsInNonMainProcess 是 ApiFeature 无法静态声明掩码时的补充标记，同样按声明判断。
        val declared = getDeclaredProperties().map { it.simpleName.asString() }.toSet()

        return FeatureInfo(
            typeName = toClassName(),
            name = name,
            categories = categories,
            description = description,
            kind = kind,
            builtIn = "isBuiltIn" in declared,
            hidden = "hidden" in declared,
            nonMainProcess = "targetProcessMask" in declared || "runsInNonMainProcess" in declared,
            isSwitch = isSwitch,
        )
    }
}

private fun List<*>.filterIsNotNullStrings(): List<String> =
    mapNotNull { it as? String }
