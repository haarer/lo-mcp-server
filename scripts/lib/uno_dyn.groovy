package com.lo.scripts.lib

import com.sun.star.uno.UnoRuntime
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.zip.ZipFile

/**
 * Dynamic UNO bridge for Groovy (closes risk R3).
 *
 * The Java-UNO bridge types every returned proxy to EXACTLY the declared return
 * type of the call that produced it (verified live: a document returned as
 * XComponent answers only XComponent). pyuno hides that; the Java bridge does
 * not — so pyuno-style `doc.text`, `doc.supportsService(...)` throw
 * MissingMethod/Property under it.
 *
 * Fix: an explicit dynamic wrapper (Dyn) around every UNO proxy handed to a
 * script. Groovy invokes a top-level class's own methodMissing/propertyMissing/
 * setProperty reliably; hooks registered on an interface metaclass do NOT fire
 * on JDK proxies (measured — see the Groovy restriction on static inner classes
 * too). Resolution: candidate interfaces (jar index + curated hot set) ->
 * queryInterface -> reflective invoke; the result is re-wrapped so the next hop
 * stays dynamic. Properties without a typed setter fall through to XPropertySet
 * (the CharWeight / RecordChanges idiom). Arguments are unwrapped (a Dyn passed
 * as an argument must arrive as its raw proxy), GStrings coerced to String, and
 * primitives widened per the declared parameter type (Groovy BigDecimal will
 * not auto-narrow to a reflection double).
 *
 * The interface index builds lazily on the first dynamic miss: curated hot
 * interfaces plus a one-pass scan of the LO UNO API jar (method name ->
 * interface). Boot cost stays ~zero.
 */
class UnoDyn {

    static final String PROXY_PREFIX = 'com.sun.star'

    /** wrap anything for the script side; non-proxies pass through untouched */
    static Object wrap(Object v) {
        if (v == null || v instanceof Dyn) return v
        // pyuno transparently unwraps the Any type-erasure wrapper; the Java
        // bridge hands it through (getSelection(), getByName(), nextElement(),
        // getPropertyValue() all return Any) — unwrap before the script touches it.
        if (v instanceof com.sun.star.uno.Any) return wrap(((com.sun.star.uno.Any) v).getObject())
        if (v instanceof Proxy) {
            def impl = v.getClass().interfaces
            if (impl != null && impl.any { it.name.startsWith(PROXY_PREFIX) }) return new Dyn(v)
        }
        return v
    }

    /** unwrap at the bridge boundary (arguments to reflective invokes) */
    static Object un(Object v) {
        if (v == null) return null
        if (v instanceof Dyn) return v.target
        if (v instanceof com.sun.star.uno.Any) return un(((com.sun.star.uno.Any) v).getObject())
        if (v instanceof CharSequence && !(v instanceof String)) return v.toString()  // GString -> String
        // Groovy number literals are BigDecimal; the JNI bridge cannot marshal
        // java.math.BigDecimal to `any` (UNO type not found). Character-property
        // values (CharWeight/CharHeight/CharUnderline) are double-ish under the
        // hood, so normalise to Double — a Long would mismatch those properties.
        if (v instanceof java.math.BigDecimal) return Double.valueOf(((java.math.BigDecimal) v).doubleValue())
        return v
    }

    /**
     * Only real UNO interfaces may be handed to queryInterface. Every Java-UNO
     * proxy also declares two bridge-internal marker interfaces that are NOT
     * UNO types — querying them makes the JNI bridge fail with "UNO type not
     * found: ...IEnvironment". These exact names must be skipped.
     */
    private static final Set<String> NOT_UNO_TYPES =
        ['com.sun.star.uno.IQueryInterface', 'com.sun.star.lib.uno.Proxy'] as Set
    static boolean isUnoInterface(Class c) {
        c != null && c.interface && !NOT_UNO_TYPES.contains(c.name)
    }

    /**
     * Java reflection will not widen a BigDecimal to a primitive double the way
     * pyuno dispatch does; coerce per declared parameter type at invoke time.
     */
    static Object[] adapt(Method m, Object[] args) {
        def pt = m.parameterTypes
        def out = new Object[args.length]
        for (int i = 0; i < args.length; i++) out[i] = coerce(un(args[i]), pt[i])
        return out
    }

    private static Object coerce(Object v, Class p) {
        if (v == null) return null
        if (Number.isInstance(v) && p.primitive) {
            Number n = (Number) v
            if (p == double || p == Double) return n.doubleValue()
            if (p == float  || p == Float)  return n.floatValue()
            if (p == long   || p == Long)   return n.longValue()
            if (p == short  || p == Short)  return n.shortValue()
            if (p == byte   || p == Byte)   return n.byteValue()
            return n.intValue()   // int / Integer
        }
        if (p == boolean || p == Boolean) {
            if (v instanceof Boolean) return v
            if (v instanceof Number) return ((Number) v).doubleValue() != 0
            if (v instanceof CharSequence) return v.toString().toLowerCase() in ['true', '1', 'yes', 'on']
        }
        if (p == String && !(v instanceof String)) return v.toString()
        if (v instanceof List && p.array) {   // e.g. PropertyValue[]
            def src = (List) v
            def arr = java.lang.reflect.Array.newInstance(p.componentType, src.size())
            src.eachWithIndex { e, i -> java.lang.reflect.Array.set(arr, i, coerce(un(e), p.componentType)) }
            return arr
        }
        // An interface-typed argument holding a UNO proxy must be marshalled to
        // the parameter's exact interface (queryInterface) — pyuno does this, but
        // Java reflection only accepts a value that is already an instance of p.
        // insertTextContent(XTextRange, XTextContent, ...) hits this constantly.
        if (p.interface && v instanceof java.lang.reflect.Proxy && !p.isInstance(v)) {
            def q = UnoRuntime.queryInterface(p, v)
            return q != null ? q : v
        }
        return v
    }

    // ---- interface index: method name -> candidate interface names ----

    static final Map<String, List<String>> INDEX = new java.util.concurrent.ConcurrentHashMap<>()
    private static volatile boolean indexed = false
    private static final Object IDX_LOCK = new Object()
    private static final Map<String, Class> CLASSES = new java.util.concurrent.ConcurrentHashMap<>()
    static final Class NONE = Object            // negative cache sentinel
    static final Object NO_METHOD = Object      // Method negative cache sentinel
    static final Map<String, Object> RESOLVED = new java.util.concurrent.ConcurrentHashMap<>()

    static final List<String> CURATED = [
        'com.sun.star.lang.XServiceInfo', 'com.sun.star.lang.XComponent',
        'com.sun.star.beans.XPropertySet', 'com.sun.star.beans.XPropertySetInfo',
        'com.sun.star.container.XIndexAccess', 'com.sun.star.container.XNameAccess',
        'com.sun.star.container.XNameContainer', 'com.sun.star.container.XNameReplace',
        'com.sun.star.container.XIndexReplace', 'com.sun.star.container.XEnumerationAccess',
        'com.sun.star.util.XEnumeration', 'com.sun.star.util.XSearchable',
        'com.sun.star.util.XReplaceable', 'com.sun.star.util.XTrackChanges',
        'com.sun.star.util.XMergeable', 'com.sun.star.util.XProtectable',
        'com.sun.star.text.XTextDocument', 'com.sun.star.text.XText',
        'com.sun.star.text.XSimpleText', 'com.sun.star.text.XTextRange',
        'com.sun.star.text.XTextCursor', 'com.sun.star.text.XTextContent',
        'com.sun.star.text.XTextViewCursor', 'com.sun.star.text.XTextViewCursorSupplier',
        'com.sun.star.text.XRedlinesSupplier', 'com.sun.star.text.XRedline',
        'com.sun.star.text.XParagraphProperties', 'com.sun.star.text.XCharacterProperties',
        'com.sun.star.text.XBookmarksSupplier', 'com.sun.star.text.XParagraphCursor',
        'com.sun.star.text.XTextSection', 'com.sun.star.text.XTextSectionsSupplier',
        'com.sun.star.text.XAutocorrectErrors',
        'com.sun.star.frame.XComponentLoader', 'com.sun.star.frame.XDesktop',
        'com.sun.star.frame.XDesktop2', 'com.sun.star.frame.XFramesSupplier',
        'com.sun.star.frame.XFrames', 'com.sun.star.frame.XFrame',
        'com.sun.star.frame.XController', 'com.sun.star.frame.XModel',
        'com.sun.star.frame.XDispatchProvider', 'com.sun.star.frame.XUntitledModel',
        'com.sun.star.view.XSelectionSupplier',
        'com.sun.star.sheet.XSpreadsheetDocument', 'com.sun.star.sheet.XSpreadsheets',
        'com.sun.star.sheet.XSpreadsheet', 'com.sun.star.sheet.XCellRangeAddressable',
        'com.sun.star.sheet.XSheetCellRange', 'com.sun.star.sheet.XFormulaToken',
        'com.sun.star.sheet.XSheetAnnotation', 'com.sun.star.sheet.XSheetAnnotationAnchor',
        'com.sun.star.sheet.XCalculatable',
        'com.sun.star.table.XCellRange', 'com.sun.star.table.XCell',
        'com.sun.star.table.XCellRangeData', 'com.sun.star.table.XCellSeries',
        'com.sun.star.table.XCellRangeFormula',
        'com.sun.star.drawing.XShape', 'com.sun.star.drawing.XShapes',
        'com.sun.star.presentation.XPresentation', 'com.sun.star.presentation.XPresentationSupplier',
    ]

    static void ensureIndex(ClassLoader loader) {
        if (indexed) return
        synchronized (IDX_LOCK) {
            if (indexed) return
            CURATED.each { try { indexMethods(Class.forName(it, false, loader)) } catch (ignored) {} }
            String jarPath = null
            try {
                def loc = Class.forName('com.sun.star.uno.UnoRuntime', false, loader)
                        .protectionDomain?.codeSource?.location
                if (loc) {
                    def f = new File(loc.toURI())
                    if (f.isFile() && f.name.endsWith('.jar')) jarPath = f.absolutePath
                }
            } catch (ignored) {}
            if (jarPath == null) {
                def guess = new File('/usr/lib/libreoffice/program/classes/libreoffice.jar')
                if (guess.isFile()) jarPath = guess.absolutePath
            }
            if (jarPath != null) {
                try {
                    def zf = new ZipFile(jarPath)
                    try {
                        def en = zf.entries()
                        while (en.hasMoreElements()) {
                            def e = en.nextElement()
                            String n = e.name
                            if (!n.startsWith('com/sun/star/') || !n.endsWith('.class') || n.contains('$')) continue
                            String cn = n[0..-7].replace('/', '.')
                            Class c
                            try { c = Class.forName(cn, false, loader) } catch (ignored) { continue }
                            if (!c.interface) continue
                            // .methods can throw NoClassDefFoundError for interfaces
                            // referencing types outside this jar; skip those.
                            try { indexMethods(c) } catch (Throwable ignored) {}
                        }
                    } finally { zf.close() }
                } catch (ignored) {}
            }
            indexed = true
        }
    }

    static void indexMethods(Class iface) {
        for (Method m : iface.methods) {
            def l = INDEX.computeIfAbsent(m.name, { k -> new ArrayList<String>() })
            synchronized (l) { if (!l.contains(iface.name)) l.add(iface.name) }
        }
    }

    static Class classFor(String name, ClassLoader loader) {
        def cached = CLASSES.get(name)
        if (cached != null) return (cached == NONE) ? null : (Class) cached
        Class c
        try { c = Class.forName(name, false, loader) } catch (ignored) { c = null }
        CLASSES.put(name, c ?: NONE)
        return c
    }

    /**
     * Resolve the interface method this proxy can actually answer for
     * (name, argc): the first candidate whose declaring interface
     * queryInterface succeeds against the target. Memoised (incl. misses).
     */
    static Method resolveMethod(Object target, String name, int argc) {
        def key = target.getClass().name + '::' + name + '/' + argc
        def cached = RESOLVED.get(key)
        if (cached != null) return (cached == NO_METHOD) ? null : (Method) cached
        def loader = UnoDyn.class.classLoader
        ensureIndex(loader)
        def names = new ArrayList<String>()
        // The proxy's OWN declared interfaces first: they are the correctly
        // typed view (e.g. getCellByPosition returns XCell), so calling through
        // them avoids name collisions with footgun interfaces (a cell also
        // answers XFastPropertySet.setValue(double), whose fast-property set
        // makes the JNI bridge fail to resolve the property's Any type).
        for (Class c : target.getClass().interfaces) {
            if (!names.contains(c.name)) names.add(c.name)
        }
        def l = INDEX.get(name)
        if (l != null) names.addAll(l)
        CURATED.each { if (!names.contains(it)) names.add(it) }
        Method found = null
        for (String n : names) {
            def c = classFor(n, loader)
            if (c == null || !isUnoInterface(c)) continue
            Method m = null
            try { m = c.methods.find { it.name == name && it.parameterCount == argc } } catch (ignored) {}
            if (m == null) continue
            // The JNI probe itself can throw (e.g. IEnvironment "UNO type not
            // found") for interfaces whose method signatures reference types the
            // bridge can't marshal — that just means this candidate does not
            // apply, so swallow it and keep scanning rather than aborting the
            // whole resolution (which would surface as a bogus tool error).
            Object typed = null
            try { typed = UnoRuntime.queryInterface(c, target) } catch (ignored) { typed = null }
            if (typed != null) { found = m; break }
        }
        RESOLVED.put(key, found ?: NO_METHOD)
        return found
    }
}

/**
 * The dynamic view of one UNO proxy. A top-level class so its own
 * methodMissing/propertyMissing/setProperty hooks actually fire (Groovy forbids
 * them on static inner classes; interface-metaclass hooks are ignored for JDK
 * proxies). Every member access resolves through UnoDyn and re-wraps the result.
 */
class Dyn {
    final Object target
    Dyn(Object t) { target = t }

    private static final Set<String> JAVA_OBJECT =
        ['wait', 'notify', 'notifyAll', 'getClass', 'hashCode', 'equals', 'toString'] as Set

    def methodMissing(String name, Object argsArr) {
        Object[] args = (argsArr instanceof Object[]) ? (Object[]) argsArr : new Object[0]
        if (name in JAVA_OBJECT) {
            Method m = target.getClass().getMethod(name, new Class[0])
            return UnoDyn.wrap(m.invoke(target))
        }
        Method m = UnoDyn.resolveMethod(target, name, args.length)
        if (m != null) {
            def typed = UnoRuntime.queryInterface(m.declaringClass, target)
            return UnoDyn.wrap(m.invoke(typed, UnoDyn.adapt(m, args)))
        }
        throw new MissingMethodException(name, target.getClass(), args)
    }

    def propertyMissing(String name) {
        // 1) an interface getter: getX / isX / x
        for (String g : ['get' + cap(name), 'is' + cap(name), name]) {
            Method m = UnoDyn.resolveMethod(target, g, 0)
            if (m != null) {
                def typed = UnoRuntime.queryInterface(m.declaringClass, target)
                return UnoDyn.wrap(m.invoke(typed))
            }
        }
        // 2) XPropertySet property (CharWeight, RecordChanges, ParaStyleName, ...)
        def xps = UnoDyn.classFor('com.sun.star.beans.XPropertySet', Dyn.class.classLoader)
        def typed = xps != null ? UnoRuntime.queryInterface(xps, target) : null
        if (typed != null) {
            for (String pn : [name, cap(name)]) {
                try { return UnoDyn.wrap(typed.getPropertyValue(pn)) } catch (ignored) {}
            }
        }
        throw new groovy.lang.MissingPropertyException(name, target.getClass())
    }

    void setProperty(String name, Object value) {
        // typed setter first
        for (String s : ['set' + cap(name), name]) {
            Method m = UnoDyn.resolveMethod(target, s, 1)
            if (m != null) {
                def typed = UnoRuntime.queryInterface(m.declaringClass, target)
                m.invoke(typed, UnoDyn.adapt(m, [value] as Object[]))
                return
            }
        }
        // then XPropertySet.setPropertyValue (canonical property name is Capitalised)
        def xps = UnoDyn.classFor('com.sun.star.beans.XPropertySet', Dyn.class.classLoader)
        def typed = xps != null ? UnoRuntime.queryInterface(xps, target) : null
        if (typed != null) { typed.setPropertyValue(cap(name), UnoDyn.un(value)); return }
        throw new groovy.lang.MissingPropertyException('set ' + name, target.getClass())
    }

    private static String cap(String s) {
        if (!s) return s
        // String concatenation only — char + String would route through
        // Character.plus in Groovy and throw.
        Character.isUpperCase(s.charAt(0)) ? s : (s.substring(0, 1).toUpperCase() + s.substring(1))
    }

    /** unwrap transparently when handed to Java (equals/hashCode keep identity) */
    @Override String toString() { return target.toString() }
}
