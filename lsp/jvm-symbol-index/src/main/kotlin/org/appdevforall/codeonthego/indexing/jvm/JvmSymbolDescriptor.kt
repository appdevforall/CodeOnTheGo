package org.appdevforall.codeonthego.indexing.jvm

import org.appdevforall.codeonthego.indexing.api.CompositeIndex
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.jvm.proto.JvmSymbolProtos
import org.appdevforall.codeonthego.indexing.jvm.proto.JvmSymbolProtos.JvmSymbolData
import org.appdevforall.codeonthego.indexing.jvm.proto.JvmSymbolProtos.NameForm

/**
 * [IndexDescriptor] for [JvmSymbol].
 *
 * Queryable fields:
 * - `name`           : prefix-searchable, for completion
 * - `package`        : exact, for package-scoped queries; interned, as few packages fill many rows
 * - `kind`           : exact, for filtering by CLASS/FUNCTION/etc.; stored as its proto number, no SQL index
 * - `receiverType`   : exact, for extension function matching (sparse)
 * - `containingClass`: exact, for member lookup; NULL only for top-level symbols, so its partial index
 *   leaves out only those rows; interned, as a class's members repeat it
 * - `language`       : exact, for Java-only or Kotlin-only queries; stored as its proto number, no SQL index
 * - `completion`     : [CompletionCandidate], NULL for rows completion never offers; indexed only with `name`
 *
 * Its [packageOf] makes a package exist for each package holding a top-level class file.
 * The payload leaves out what the columns hold, which SQLiteIndex restores: the key, source id, short
 * name, package, kind, language, containing class and receiver type. It also leaves out the name when
 * the key spells it ([NameForm]). With no [keyLookups], a lookup by key alone scans the table: no
 * production query makes one (ADFA-7485). A row stores its key without the containing class it
 * starts with ([keyPrefixField]).
 *
 * Blob serialization uses Protobuf with `oneof` for type-specific data.
 */
object JvmSymbolDescriptor : IndexDescriptor<JvmSymbol> {
	const val KEY_NAME = "name"
	const val KEY_PACKAGE = "package"
	const val KEY_KIND = "kind"
	const val KEY_RECEIVER_TYPE = "receiverType"
	const val KEY_CONTAINING_CLASS = "containingClass"
	const val KEY_LANGUAGE = "language"
	const val KEY_COMPLETION = "completion"

	override val name: String = "jvm_symbols"

	override val fields: List<IndexField> =
		listOf(
			IndexField(name = KEY_NAME, prefixSearchable = true),
			IndexField(name = KEY_PACKAGE, interned = true),
			IndexField(name = KEY_KIND, selective = false, codes = JvmSymbolKind.entries.associate { it.name to kindToProto(it).number }),
			IndexField(name = KEY_RECEIVER_TYPE, sparse = true),
			IndexField(name = KEY_CONTAINING_CLASS, sparse = true, interned = true),
			IndexField(
				name = KEY_LANGUAGE,
				selective = false,
				codes = JvmSourceLanguage.entries.associate { it.name to languageToProto(it).number },
			),
			IndexField(
				name = KEY_COMPLETION,
				sparse = true,
				codes = mapOf(CompletionCandidate.ANYWHERE.name to 1, CompletionCandidate.TOP_LEVEL.name to 2),
			),
		)

	/** Completion's candidates by name, and nothing else (ADFA-7439): about 20,000 rows on a Galaxy J7. */
	override val compositeIndexes: List<CompositeIndex> =
		listOf(CompositeIndex(listOf(KEY_COMPLETION, KEY_NAME), partialOn = KEY_COMPLETION))

	override fun fieldValues(entry: JvmSymbol): Map<String, String?> =
		mapOf(
			KEY_NAME to entry.shortName,
			KEY_PACKAGE to entry.packageName,
			KEY_KIND to entry.kind.name,
			KEY_RECEIVER_TYPE to entry.receiverTypeName,
			KEY_CONTAINING_CLASS to entry.containingClassName.ifEmpty { null },
			KEY_LANGUAGE to entry.language.name,
			KEY_COMPLETION to CompletionCandidate.of(entry)?.name,
		)

	/**
	 * Returns the package of a top-level class file, `null` for anything else.
	 *
	 * A package exists only where a top-level class file is, as on the classpath: members, nested
	 * classes and type aliases name a package but never put a class file in it.
	 */
	override fun packageOf(entry: JvmSymbol): String? = entry.packageName.takeIf { entry.kind.isJvmClass && entry.isTopLevel }

	override fun serialize(entry: JvmSymbol): ByteArray = toProto(entry).toByteArray()

	/** The columns the payload leaves out. */
	override val restoredFields: List<String> =
		listOf(KEY_NAME, KEY_PACKAGE, KEY_KIND, KEY_LANGUAGE, KEY_CONTAINING_CLASS, KEY_RECEIVER_TYPE)

	override val keyLookups: Boolean = false

	override val keyPrefixField: String = KEY_CONTAINING_CLASS

	override fun deserialize(bytes: ByteArray): JvmSymbol =
		throw UnsupportedOperationException("A JvmSymbol payload is decoded with its key, source id and columns")

	override fun deserialize(
		bytes: ByteArray,
		key: String,
		sourceId: String,
		restored: Map<String, String?>,
	): JvmSymbol = fromProto(JvmSymbolData.parseFrom(bytes), key, sourceId, restored)

	private fun toProto(s: JvmSymbol): JvmSymbolData {
		val builder =
			JvmSymbolData
				.newBuilder()
				.setVisibility(visibilityToProto(s.visibility))
				.setIsDeprecated(s.isDeprecated)
		val form = NameForm.entries.firstOrNull { it != NameForm.NAME_EXPLICIT && it.nameFrom(s.key) == s.name }
		if (form == null) builder.setName(s.name) else builder.setNameForm(form)

		when (val data = s.data) {
			is JvmClassInfo -> builder.setClassData(classInfoToProto(data, s.key))
			is JvmFunctionInfo -> builder.setFunctionData(functionInfoToProto(data))
			is JvmFieldInfo -> builder.setFieldData(fieldInfoToProto(data))
			is JvmEnumEntryInfo -> builder.setEnumEntryData(enumEntryToProto(data))
			is JvmTypeAliasInfo -> builder.setTypeAliasData(typeAliasToProto(data))
		}

		return builder.build()
	}

	private fun classInfoToProto(
		d: JvmClassInfo,
		key: String,
	): JvmSymbolProtos.ClassData {
		val builder =
			JvmSymbolProtos.ClassData
				.newBuilder()
				.addAllSupertypeNames(d.supertypeNames)
				.addAllTypeParameters(d.typeParameters)
				.setIsAbstract(d.isAbstract)
				.setIsFinal(d.isFinal)
				.setIsInner(d.isInner)
				.setIsStatic(d.isStatic)
		if (d.internalName != key) builder.setInternalName(d.internalName)

		d.kotlin?.let { kd ->
			builder.setKotlin(
				JvmSymbolProtos.KotlinClassData
					.newBuilder()
					.setIsData(kd.isData)
					.setIsValue(kd.isValue)
					.setIsSealed(kd.isSealed)
					.setIsFunInterface(kd.isFunInterface)
					.setIsExpect(kd.isExpect)
					.setIsActual(kd.isActual)
					.setIsExternal(kd.isExternal)
					.addAllSealedSubclasses(kd.sealedSubclasses)
					.setCompanionObjectName(kd.companionObjectName),
			)
		}

		return builder.build()
	}

	private fun functionInfoToProto(d: JvmFunctionInfo): JvmSymbolProtos.FunctionData {
		val builder =
			JvmSymbolProtos.FunctionData
				.newBuilder()
				.setReturnTypeName(d.returnTypeName)
				.setReturnTypeDisplayName(d.returnTypeDisplayName)
				.setParameterCount(d.parameterCount)
				.addAllParameters(d.parameters.map { paramToProto(it) })
				.setSignatureDisplay(d.signatureDisplay)
				.addAllTypeParameters(d.typeParameters)
				.setIsStatic(d.isStatic)
				.setIsAbstract(d.isAbstract)
				.setIsFinal(d.isFinal)

		d.kotlin?.let { kd ->
			builder.setKotlin(
				JvmSymbolProtos.KotlinFunctionData
					.newBuilder()
					.setReceiverTypeDisplayName(kd.receiverTypeDisplayName)
					.setIsSuspend(kd.isSuspend)
					.setIsInline(kd.isInline)
					.setIsInfix(kd.isInfix)
					.setIsOperator(kd.isOperator)
					.setIsTailrec(kd.isTailrec)
					.setIsExternal(kd.isExternal)
					.setIsExpect(kd.isExpect)
					.setIsActual(kd.isActual)
					.setIsReturnTypeNullable(kd.isReturnTypeNullable),
			)
		}

		return builder.build()
	}

	private fun paramToProto(p: JvmParameterInfo): JvmSymbolProtos.ParameterData =
		JvmSymbolProtos.ParameterData
			.newBuilder()
			.setName(p.name)
			.setTypeName(p.typeName)
			.setTypeDisplayName(p.typeDisplayName)
			.setHasDefaultValue(p.hasDefaultValue)
			.setIsCrossinline(p.isCrossinline)
			.setIsNoinline(p.isNoinline)
			.setIsVararg(p.isVararg)
			.build()

	private fun fieldInfoToProto(d: JvmFieldInfo): JvmSymbolProtos.FieldData {
		val builder =
			JvmSymbolProtos.FieldData
				.newBuilder()
				.setTypeName(d.typeName)
				.setTypeDisplayName(d.typeDisplayName)
				.setIsStatic(d.isStatic)
				.setIsFinal(d.isFinal)
				.setConstantValue(d.constantValue)

		d.kotlin?.let { kd ->
			builder.setKotlin(
				JvmSymbolProtos.KotlinPropertyData
					.newBuilder()
					.setReceiverTypeDisplayName(kd.receiverTypeDisplayName)
					.setIsConst(kd.isConst)
					.setIsLateinit(kd.isLateinit)
					.setHasGetter(kd.hasGetter)
					.setHasSetter(kd.hasSetter)
					.setIsDelegated(kd.isDelegated)
					.setIsExpect(kd.isExpect)
					.setIsActual(kd.isActual)
					.setIsExternal(kd.isExternal)
					.setIsTypeNullable(kd.isTypeNullable),
			)
		}

		return builder.build()
	}

	private fun enumEntryToProto(d: JvmEnumEntryInfo): JvmSymbolProtos.EnumEntryData =
		JvmSymbolProtos.EnumEntryData
			.newBuilder()
			.setOrdinal(d.ordinal)
			.build()

	private fun typeAliasToProto(d: JvmTypeAliasInfo): JvmSymbolProtos.TypeAliasData =
		JvmSymbolProtos.TypeAliasData
			.newBuilder()
			.setExpandedTypeName(d.expandedTypeName)
			.setExpandedTypeDisplayName(d.expandedTypeDisplayName)
			.addAllTypeParameters(d.typeParameters)
			.build()

	private fun fromProto(
		p: JvmSymbolData,
		key: String,
		sourceId: String,
		restored: Map<String, String?>,
	): JvmSymbol {
		val containingClass = restored[KEY_CONTAINING_CLASS].orEmpty()
		val receiverType = restored[KEY_RECEIVER_TYPE].orEmpty()
		return JvmSymbol(
			key = key,
			sourceId = sourceId,
			name = p.nameForm.nameFrom(key) ?: p.name,
			shortName = restored[KEY_NAME].orEmpty(),
			packageName = restored[KEY_PACKAGE].orEmpty(),
			kind = JvmSymbolKind.valueOf(restored.getValue(KEY_KIND)!!),
			language = JvmSourceLanguage.valueOf(restored.getValue(KEY_LANGUAGE)!!),
			visibility = visibilityFromProto(p.visibility),
			isDeprecated = p.isDeprecated,
			data = dataFromProto(p, key, containingClass, receiverType),
		)
	}

	private fun dataFromProto(
		p: JvmSymbolData,
		key: String,
		containingClass: String,
		receiverType: String,
	): JvmSymbolInfo =
		when (p.dataCase) {
			JvmSymbolData.DataCase.CLASS_DATA -> classInfoFromProto(p.classData, key, containingClass)
			JvmSymbolData.DataCase.FUNCTION_DATA -> functionInfoFromProto(p.functionData, containingClass, receiverType)
			JvmSymbolData.DataCase.FIELD_DATA -> fieldInfoFromProto(p.fieldData, containingClass, receiverType)
			JvmSymbolData.DataCase.ENUM_ENTRY_DATA -> enumEntryFromProto(p.enumEntryData, containingClass)
			JvmSymbolData.DataCase.TYPE_ALIAS_DATA -> typeAliasFromProto(p.typeAliasData, containingClass)
			else -> JvmClassInfo() // fallback
		}

	private fun classInfoFromProto(
		p: JvmSymbolProtos.ClassData,
		key: String,
		containingClass: String,
	): JvmClassInfo {
		val kotlin =
			if (p.hasKotlin()) {
				val kd = p.kotlin
				KotlinClassInfo(
					isData = kd.isData,
					isValue = kd.isValue,
					isSealed = kd.isSealed,
					isFunInterface = kd.isFunInterface,
					isExpect = kd.isExpect,
					isActual = kd.isActual,
					isExternal = kd.isExternal,
					sealedSubclasses = kd.sealedSubclassesList.toList(),
					companionObjectName = kd.companionObjectName,
				)
			} else {
				null
			}

		return JvmClassInfo(
			internalName = if (p.hasInternalName()) p.internalName else key,
			containingClassName = containingClass,
			supertypeNames = p.supertypeNamesList.toList(),
			typeParameters = p.typeParametersList.toList(),
			isAbstract = p.isAbstract,
			isFinal = p.isFinal,
			isInner = p.isInner,
			isStatic = p.isStatic,
			kotlin = kotlin,
		)
	}

	private fun functionInfoFromProto(
		p: JvmSymbolProtos.FunctionData,
		containingClass: String,
		receiverType: String,
	): JvmFunctionInfo {
		val kotlin =
			if (p.hasKotlin()) {
				val kd = p.kotlin
				KotlinFunctionInfo(
					receiverTypeName = receiverType,
					receiverTypeDisplayName = kd.receiverTypeDisplayName,
					isSuspend = kd.isSuspend,
					isInline = kd.isInline,
					isInfix = kd.isInfix,
					isOperator = kd.isOperator,
					isTailrec = kd.isTailrec,
					isExternal = kd.isExternal,
					isExpect = kd.isExpect,
					isActual = kd.isActual,
					isReturnTypeNullable = kd.isReturnTypeNullable,
				)
			} else {
				null
			}

		return JvmFunctionInfo(
			containingClassName = containingClass,
			returnTypeName = p.returnTypeName,
			returnTypeDisplayName = p.returnTypeDisplayName,
			parameterCount = p.parameterCount,
			parameters = p.parametersList.map { paramFromProto(it) },
			signatureDisplay = p.signatureDisplay,
			typeParameters = p.typeParametersList.toList(),
			isStatic = p.isStatic,
			isAbstract = p.isAbstract,
			isFinal = p.isFinal,
			kotlin = kotlin,
		)
	}

	private fun paramFromProto(p: JvmSymbolProtos.ParameterData): JvmParameterInfo =
		JvmParameterInfo(
			name = p.name,
			typeName = p.typeName,
			typeDisplayName = p.typeDisplayName,
			hasDefaultValue = p.hasDefaultValue,
			isCrossinline = p.isCrossinline,
			isNoinline = p.isNoinline,
			isVararg = p.isVararg,
		)

	private fun fieldInfoFromProto(
		p: JvmSymbolProtos.FieldData,
		containingClass: String,
		receiverType: String,
	): JvmFieldInfo {
		val kotlin =
			if (p.hasKotlin()) {
				val kd = p.kotlin
				KotlinPropertyInfo(
					receiverTypeName = receiverType,
					receiverTypeDisplayName = kd.receiverTypeDisplayName,
					isConst = kd.isConst,
					isLateinit = kd.isLateinit,
					hasGetter = kd.hasGetter,
					hasSetter = kd.hasSetter,
					isDelegated = kd.isDelegated,
					isExpect = kd.isExpect,
					isActual = kd.isActual,
					isExternal = kd.isExternal,
					isTypeNullable = kd.isTypeNullable,
				)
			} else {
				null
			}

		return JvmFieldInfo(
			containingClassName = containingClass,
			typeName = p.typeName,
			typeDisplayName = p.typeDisplayName,
			isStatic = p.isStatic,
			isFinal = p.isFinal,
			constantValue = p.constantValue,
			kotlin = kotlin,
		)
	}

	private fun enumEntryFromProto(
		p: JvmSymbolProtos.EnumEntryData,
		containingClass: String,
	): JvmEnumEntryInfo =
		JvmEnumEntryInfo(
			containingClassName = containingClass,
			ordinal = p.ordinal,
		)

	private fun typeAliasFromProto(
		p: JvmSymbolProtos.TypeAliasData,
		containingClass: String,
	): JvmTypeAliasInfo =
		JvmTypeAliasInfo(
			containingClassName = containingClass,
			expandedTypeName = p.expandedTypeName,
			expandedTypeDisplayName = p.expandedTypeDisplayName,
			typeParameters = p.typeParametersList.toList(),
		)

	private fun kindToProto(k: JvmSymbolKind) =
		when (k) {
			JvmSymbolKind.CLASS -> JvmSymbolProtos.JvmSymbolKind.KIND_CLASS
			JvmSymbolKind.INTERFACE -> JvmSymbolProtos.JvmSymbolKind.KIND_INTERFACE
			JvmSymbolKind.ENUM -> JvmSymbolProtos.JvmSymbolKind.KIND_ENUM
			JvmSymbolKind.ENUM_ENTRY -> JvmSymbolProtos.JvmSymbolKind.KIND_ENUM_ENTRY
			JvmSymbolKind.ANNOTATION_CLASS -> JvmSymbolProtos.JvmSymbolKind.KIND_ANNOTATION_CLASS
			JvmSymbolKind.OBJECT -> JvmSymbolProtos.JvmSymbolKind.KIND_OBJECT
			JvmSymbolKind.COMPANION_OBJECT -> JvmSymbolProtos.JvmSymbolKind.KIND_COMPANION_OBJECT
			JvmSymbolKind.DATA_CLASS -> JvmSymbolProtos.JvmSymbolKind.KIND_DATA_CLASS
			JvmSymbolKind.VALUE_CLASS -> JvmSymbolProtos.JvmSymbolKind.KIND_VALUE_CLASS
			JvmSymbolKind.SEALED_CLASS -> JvmSymbolProtos.JvmSymbolKind.KIND_SEALED_CLASS
			JvmSymbolKind.SEALED_INTERFACE -> JvmSymbolProtos.JvmSymbolKind.KIND_SEALED_INTERFACE
			JvmSymbolKind.FUNCTION -> JvmSymbolProtos.JvmSymbolKind.KIND_FUNCTION
			JvmSymbolKind.EXTENSION_FUNCTION -> JvmSymbolProtos.JvmSymbolKind.KIND_EXTENSION_FUNCTION
			JvmSymbolKind.CONSTRUCTOR -> JvmSymbolProtos.JvmSymbolKind.KIND_CONSTRUCTOR
			JvmSymbolKind.PROPERTY -> JvmSymbolProtos.JvmSymbolKind.KIND_PROPERTY
			JvmSymbolKind.EXTENSION_PROPERTY -> JvmSymbolProtos.JvmSymbolKind.KIND_EXTENSION_PROPERTY
			JvmSymbolKind.FIELD -> JvmSymbolProtos.JvmSymbolKind.KIND_FIELD
			JvmSymbolKind.TYPE_ALIAS -> JvmSymbolProtos.JvmSymbolKind.KIND_TYPE_ALIAS
			JvmSymbolKind.FILE_FACADE -> JvmSymbolProtos.JvmSymbolKind.KIND_FILE_FACADE
		}

	private fun languageToProto(l: JvmSourceLanguage) =
		when (l) {
			JvmSourceLanguage.JAVA -> JvmSymbolProtos.JvmSourceLanguage.LANGUAGE_JAVA
			JvmSourceLanguage.KOTLIN -> JvmSymbolProtos.JvmSourceLanguage.LANGUAGE_KOTLIN
		}

	private fun visibilityToProto(v: JvmVisibility) =
		when (v) {
			JvmVisibility.PUBLIC -> JvmSymbolProtos.JvmVisibility.VISIBILITY_PUBLIC
			JvmVisibility.PROTECTED -> JvmSymbolProtos.JvmVisibility.VISIBILITY_PROTECTED
			JvmVisibility.INTERNAL -> JvmSymbolProtos.JvmVisibility.VISIBILITY_INTERNAL
			JvmVisibility.PRIVATE -> JvmSymbolProtos.JvmVisibility.VISIBILITY_PRIVATE
			JvmVisibility.PACKAGE_PRIVATE -> JvmSymbolProtos.JvmVisibility.VISIBILITY_PACKAGE_PRIVATE
		}

	private fun visibilityFromProto(v: JvmSymbolProtos.JvmVisibility) =
		when (v) {
			JvmSymbolProtos.JvmVisibility.VISIBILITY_PUBLIC -> JvmVisibility.PUBLIC
			JvmSymbolProtos.JvmVisibility.VISIBILITY_PROTECTED -> JvmVisibility.PROTECTED
			JvmSymbolProtos.JvmVisibility.VISIBILITY_INTERNAL -> JvmVisibility.INTERNAL
			JvmSymbolProtos.JvmVisibility.VISIBILITY_PRIVATE -> JvmVisibility.PRIVATE
			JvmSymbolProtos.JvmVisibility.VISIBILITY_PACKAGE_PRIVATE -> JvmVisibility.PACKAGE_PRIVATE
			else -> JvmVisibility.PUBLIC
		}
}

/** The name this form rebuilds from [key]; [NameForm.NAME_EXPLICIT] has none, so the payload holds it. */
internal fun NameForm.nameFrom(key: String): String? =
	when (this) {
		NameForm.NAME_KEY -> {
			key
		}

		NameForm.NAME_KEY_DOTTED -> {
			key.replace('/', '.').replace('$', '.')
		}

		NameForm.NAME_KEY_MEMBER -> {
			val hash = key.indexOf('#')
			val end = if (hash < 0) -1 else key.indexOfAny(charArrayOf('(', '@'), hash)
			if (end < 0) null else key.substring(0, end)
		}

		NameForm.NAME_EXPLICIT, NameForm.UNRECOGNIZED -> {
			null
		}
	}
