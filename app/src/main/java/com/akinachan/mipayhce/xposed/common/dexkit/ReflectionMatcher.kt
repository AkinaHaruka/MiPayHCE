package com.akinachan.mipayhce.xposed.common.dexkit

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/**
 * Generic, vendor-agnostic reflection matcher and safe invocation utility.
 *
 * Supports structural lookup of classes, methods, fields, and constructors by exact/assignable
 * types, parameter signatures, return types, generic `List<T>` / `Collection<T>` / `Map<K, V>`
 * type arguments, and superclass traversal.
 */
object ReflectionMatcher {

    // -------------------------------------------------------------------------
    // Class loading & type matching
    // -------------------------------------------------------------------------

    fun loadClassOrNull(classLoader: ClassLoader, className: String): Class<*>? {
        if (className.isBlank()) return null
        return try {
            Class.forName(className, false, classLoader)
        } catch (_: Throwable) {
            null
        }
    }

    fun loadClassOrNull(classLoader: ClassLoader, vararg candidateNames: String): Class<*>? {
        for (name in candidateNames) {
            val cls = loadClassOrNull(classLoader, name)
            if (cls != null) return cls
        }
        return null
    }

    /**
     * Checks whether [actual] matches [expected] either strictly (`exact = true`) or via
     * assignability (`expected.isAssignableFrom(actual)`).
     */
    fun typeMatches(actual: Class<*>, expected: Class<*>, exact: Boolean = false): Boolean {
        return if (exact) {
            actual == expected
        } else {
            actual == expected || expected.isAssignableFrom(actual)
        }
    }

    /**
     * Resolves a generic [Type] (`Class`, `ParameterizedType`, `WildcardType`, `TypeVariable`)
     * to its raw [Class], if determinable.
     */
    fun resolveRawClass(type: Type?): Class<*>? {
        return when (type) {
            is Class<*> -> type
            is ParameterizedType -> type.rawType as? Class<*>
            is WildcardType -> type.upperBounds.firstOrNull()?.let(::resolveRawClass)
            is TypeVariable<*> -> type.bounds.firstOrNull()?.let(::resolveRawClass)
            else -> null
        }
    }

    /**
     * Extracts the raw [Class] of the generic type argument at [index] from a [ParameterizedType].
     */
    fun getParameterizedTypeArgument(type: Type?, index: Int): Class<*>? {
        val parameterized = type as? ParameterizedType ?: return null
        val arg = parameterized.actualTypeArguments.getOrNull(index) ?: return null
        return resolveRawClass(arg)
    }

    // -------------------------------------------------------------------------
    // Field matching (with superclass traversal)
    // -------------------------------------------------------------------------

    fun findFields(
        clazz: Class<*>,
        includeSuperclasses: Boolean = true,
        predicate: (Field) -> Boolean
    ): List<Field> {
        val matches = ArrayList<Field>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = try {
                current.declaredFields
            } catch (_: Throwable) {
                emptyArray()
            }
            for (field in declared) {
                if (predicate(field)) {
                    field.isAccessible = true
                    matches.add(field)
                }
            }
            if (!includeSuperclasses) break
            current = current.superclass
        }
        return matches
    }

    fun findField(
        clazz: Class<*>,
        includeSuperclasses: Boolean = true,
        predicate: (Field) -> Boolean
    ): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = try {
                current.declaredFields
            } catch (_: Throwable) {
                emptyArray()
            }
            for (field in declared) {
                if (predicate(field)) {
                    field.isAccessible = true
                    return field
                }
            }
            if (!includeSuperclasses) break
            current = current.superclass
        }
        return null
    }

    fun findFieldByName(
        clazz: Class<*>,
        name: String,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { it.name == name }
    }

    fun findFieldsByType(
        clazz: Class<*>,
        fieldType: Class<*>,
        exact: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): List<Field> {
        return findFields(clazz, includeSuperclasses) { field ->
            matchesStatic(field.modifiers, isStatic) && typeMatches(field.type, fieldType, exact)
        }
    }

    fun findFieldByType(
        clazz: Class<*>,
        fieldType: Class<*>,
        exact: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { field ->
            matchesStatic(field.modifiers, isStatic) && typeMatches(field.type, fieldType, exact)
        }
    }

    fun findFieldByTypeName(
        clazz: Class<*>,
        typeName: String,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { field ->
            matchesStatic(field.modifiers, isStatic) && field.type.name == typeName
        }
    }

    /**
     * Finds a `List<T>` field whose generic element type matches [elementType].
     */
    fun findListFieldByElementType(
        clazz: Class<*>,
        elementType: Class<*>,
        exactElement: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { field ->
            if (!matchesStatic(field.modifiers, isStatic)) return@findField false
            if (!List::class.java.isAssignableFrom(field.type)) return@findField false
            val actualElem = getParameterizedTypeArgument(field.genericType, 0) ?: return@findField false
            typeMatches(actualElem, elementType, exactElement)
        }
    }

    /**
     * Finds a `Collection<T>` field whose generic element type matches [elementType].
     */
    fun findCollectionFieldByElementType(
        clazz: Class<*>,
        elementType: Class<*>,
        exactElement: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { field ->
            if (!matchesStatic(field.modifiers, isStatic)) return@findField false
            if (!Collection::class.java.isAssignableFrom(field.type)) return@findField false
            val actualElem = getParameterizedTypeArgument(field.genericType, 0) ?: return@findField false
            typeMatches(actualElem, elementType, exactElement)
        }
    }

    /**
     * Finds a `Map<K, V>` field whose generic key and/or value types match [keyType] / [valueType].
     */
    fun findMapFieldByTypes(
        clazz: Class<*>,
        keyType: Class<*>? = null,
        valueType: Class<*>? = null,
        exact: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Field? {
        return findField(clazz, includeSuperclasses) { field ->
            if (!matchesStatic(field.modifiers, isStatic)) return@findField false
            if (!Map::class.java.isAssignableFrom(field.type)) return@findField false
            if (keyType != null) {
                val actualKey = getParameterizedTypeArgument(field.genericType, 0) ?: return@findField false
                if (!typeMatches(actualKey, keyType, exact)) return@findField false
            }
            if (valueType != null) {
                val actualVal = getParameterizedTypeArgument(field.genericType, 1) ?: return@findField false
                if (!typeMatches(actualVal, valueType, exact)) return@findField false
            }
            true
        }
    }

    // -------------------------------------------------------------------------
    // Method matching (with superclass traversal)
    // -------------------------------------------------------------------------

    fun findMethods(
        clazz: Class<*>,
        includeSuperclasses: Boolean = true,
        predicate: (Method) -> Boolean
    ): List<Method> {
        val matches = ArrayList<Method>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = try {
                current.declaredMethods
            } catch (_: Throwable) {
                emptyArray()
            }
            for (method in declared) {
                if (predicate(method)) {
                    method.isAccessible = true
                    matches.add(method)
                }
            }
            if (!includeSuperclasses) break
            current = current.superclass
        }
        return matches
    }

    fun findMethod(
        clazz: Class<*>,
        includeSuperclasses: Boolean = true,
        predicate: (Method) -> Boolean
    ): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val declared = try {
                current.declaredMethods
            } catch (_: Throwable) {
                emptyArray()
            }
            for (method in declared) {
                if (predicate(method)) {
                    method.isAccessible = true
                    return method
                }
            }
            if (!includeSuperclasses) break
            current = current.superclass
        }
        return null
    }

    fun findMethodsBySignature(
        clazz: Class<*>,
        returnType: Class<*>? = null,
        paramTypes: List<Class<*>>? = null,
        exactReturn: Boolean = false,
        exactParams: Boolean = false,
        isStatic: Boolean? = null,
        name: String? = null,
        includeSuperclasses: Boolean = true
    ): List<Method> {
        return findMethods(clazz, includeSuperclasses) { method ->
            matchesMethodSignature(
                method = method,
                returnType = returnType,
                paramTypes = paramTypes,
                exactReturn = exactReturn,
                exactParams = exactParams,
                isStatic = isStatic,
                name = name
            )
        }
    }

    fun findMethodBySignature(
        clazz: Class<*>,
        returnType: Class<*>? = null,
        paramTypes: List<Class<*>>? = null,
        exactReturn: Boolean = false,
        exactParams: Boolean = false,
        isStatic: Boolean? = null,
        name: String? = null,
        includeSuperclasses: Boolean = true
    ): Method? {
        return findMethod(clazz, includeSuperclasses) { method ->
            matchesMethodSignature(
                method = method,
                returnType = returnType,
                paramTypes = paramTypes,
                exactReturn = exactReturn,
                exactParams = exactParams,
                isStatic = isStatic,
                name = name
            )
        }
    }

    fun findMethodByReturnType(
        clazz: Class<*>,
        returnType: Class<*>,
        paramCount: Int? = null,
        exactReturn: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Method? {
        return findMethod(clazz, includeSuperclasses) { method ->
            matchesStatic(method.modifiers, isStatic) &&
                typeMatches(method.returnType, returnType, exactReturn) &&
                (paramCount == null || method.parameterCount == paramCount)
        }
    }

    fun findMethodByName(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>
    ): Method? {
        return findMethodBySignature(
            clazz = clazz,
            paramTypes = paramTypes.toList(),
            exactParams = true,
            name = name,
            includeSuperclasses = true
        )
    }

    fun findMethodByNameAndParamCount(
        clazz: Class<*>,
        name: String,
        paramCount: Int,
        includeSuperclasses: Boolean = true
    ): Method? {
        return findMethod(clazz, includeSuperclasses) { method ->
            method.name == name && method.parameterCount == paramCount
        }
    }

    /**
     * Finds a method whose return type is `List<T>` with generic element type matching [elementType].
     */
    fun findListReturnMethodByElementType(
        clazz: Class<*>,
        elementType: Class<*>,
        paramTypes: List<Class<*>>? = null,
        exactElement: Boolean = false,
        exactParams: Boolean = false,
        isStatic: Boolean? = null,
        includeSuperclasses: Boolean = true
    ): Method? {
        return findMethod(clazz, includeSuperclasses) { method ->
            if (!matchesStatic(method.modifiers, isStatic)) return@findMethod false
            if (!List::class.java.isAssignableFrom(method.returnType)) return@findMethod false
            if (paramTypes != null && !paramsMatch(method.parameterTypes, paramTypes, exactParams)) {
                return@findMethod false
            }
            val actualElem = getParameterizedTypeArgument(method.genericReturnType, 0)
                ?: return@findMethod false
            typeMatches(actualElem, elementType, exactElement)
        }
    }

    // -------------------------------------------------------------------------
    // Constructor matching
    // -------------------------------------------------------------------------

    fun findConstructors(
        clazz: Class<*>,
        predicate: (Constructor<*>) -> Boolean
    ): List<Constructor<*>> {
        val declared = try {
            clazz.declaredConstructors
        } catch (_: Throwable) {
            emptyArray()
        }
        val matches = ArrayList<Constructor<*>>()
        for (ctor in declared) {
            if (predicate(ctor)) {
                ctor.isAccessible = true
                matches.add(ctor)
            }
        }
        return matches
    }

    fun findConstructor(clazz: Class<*>, vararg paramTypes: Class<*>): Constructor<*>? {
        return findConstructorMatching(clazz, paramTypes.toList(), exact = true)
    }

    fun findConstructorMatching(
        clazz: Class<*>,
        paramTypes: List<Class<*>>,
        exact: Boolean = false
    ): Constructor<*>? {
        val declared = try {
            clazz.declaredConstructors
        } catch (_: Throwable) {
            return null
        }
        for (ctor in declared) {
            if (paramsMatch(ctor.parameterTypes, paramTypes, exact)) {
                ctor.isAccessible = true
                return ctor
            }
        }
        return null
    }

    fun findConstructorByParamCount(clazz: Class<*>, paramCount: Int): Constructor<*>? {
        val declared = try {
            clazz.declaredConstructors
        } catch (_: Throwable) {
            return null
        }
        for (ctor in declared) {
            if (ctor.parameterCount == paramCount) {
                ctor.isAccessible = true
                return ctor
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Safe field access & invocation
    // -------------------------------------------------------------------------

    fun getFieldValue(target: Any?, field: Field): Any? {
        return try {
            field.isAccessible = true
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    fun <T> getFieldValueAs(target: Any?, field: Field, expectedType: Class<T>): T? {
        val value = getFieldValue(target, field) ?: return null
        return if (expectedType.isInstance(value)) expectedType.cast(value) else null
    }

    fun getFieldValueByType(
        target: Any,
        fieldType: Class<*>,
        exact: Boolean = false,
        includeSuperclasses: Boolean = true
    ): Any? {
        val field = findFieldByType(
            clazz = target.javaClass,
            fieldType = fieldType,
            exact = exact,
            isStatic = false,
            includeSuperclasses = includeSuperclasses
        ) ?: return null
        return getFieldValue(target, field)
    }

    fun setFieldValue(target: Any?, field: Field, value: Any?): Boolean {
        return try {
            field.isAccessible = true
            field.set(target, value)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun invokeMethod(target: Any?, method: Method, vararg args: Any?): Any? {
        return invokeMethodResult(target, method, *args).getOrNull()
    }

    fun invokeMethodResult(target: Any?, method: Method, vararg args: Any?): Result<Any?> {
        return try {
            method.isAccessible = true
            Result.success(method.invoke(target, *args))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun newInstance(constructor: Constructor<*>, vararg args: Any?): Any? {
        return try {
            constructor.isAccessible = true
            constructor.newInstance(*args)
        } catch (_: Throwable) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Internal matching helpers
    // -------------------------------------------------------------------------

    private fun matchesStatic(modifiers: Int, isStatic: Boolean?): Boolean {
        return isStatic == null || Modifier.isStatic(modifiers) == isStatic
    }

    private fun matchesMethodSignature(
        method: Method,
        returnType: Class<*>?,
        paramTypes: List<Class<*>>?,
        exactReturn: Boolean,
        exactParams: Boolean,
        isStatic: Boolean?,
        name: String?
    ): Boolean {
        if (name != null && method.name != name) return false
        if (!matchesStatic(method.modifiers, isStatic)) return false
        if (returnType != null && !typeMatches(method.returnType, returnType, exactReturn)) {
            return false
        }
        if (paramTypes != null && !paramsMatch(method.parameterTypes, paramTypes, exactParams)) {
            return false
        }
        return true
    }

    private fun paramsMatch(
        actual: Array<Class<*>>,
        expected: List<Class<*>>,
        exact: Boolean
    ): Boolean {
        if (actual.size != expected.size) return false
        for (i in actual.indices) {
            if (!typeMatches(actual[i], expected[i], exact)) return false
        }
        return true
    }
}
