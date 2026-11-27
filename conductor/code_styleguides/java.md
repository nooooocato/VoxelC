# Modern Java (JDK 25) Style Guide Summary

This document outlines coding standards, modern language practices, and API guidelines for Java development targeting JDK 25, designed to guide teams transitioning from legacy patterns (such as Java 8/11) to modern Java idioms.

> **Note on JDK 25 Feature Maturity:**
> - **Standard (Final) Features:** Class-File API (JEP 484), Stream Gatherers (JEP 485), Scoped Values (JEP 506), Flexible Constructor Bodies (JEP 513), Foreign Function & Memory API (JEP 454), Virtual Threads, Record Patterns, Pattern Matching for Switch, Sequenced Collections.
> - **Preview Features (Requires `--enable-preview`):** Structured Concurrency (JEP 505). Verify team build profiles before enabling preview features in production.

---

## 1. General Principles

- **Readability:** Code should be easy to read and understand by humans; avoid overly clever or obscure constructs.
- **Consistency:** Follow existing patterns in the codebase and maintain consistent formatting, naming, and structure.
- **Simplicity:** Prefer simple solutions over complex ones; break down complex logic into smaller, manageable parts.
- **Maintainability:** Write code that is easy to modify and extend while minimizing external dependencies and coupling.
- **Documentation:** Document *why* something is done, not just *what*, and keep documentation synchronized with code changes.

## 2. Source File Basics & Formatting

- **File Encoding:** UTF-8.
- **Indentation:** +4 spaces per block. Tabs are forbidden.
- **Braces:** Required for all control structures (`if`, `for`, `while`), even single-line bodies; use K&R style ("Egyptian brackets").
- **Column Limit:** 100 or 120 characters.
- **Line-wrapping:** Continuation lines must be indented at least +4 spaces.
- **Imports:** Wildcard imports (e.g., `import java.util.*;`) are forbidden.

## 3. Modern Language Features & Data Modeling

- **Data Carriers:** Use `record` for DTOs, value objects, domain events, and temporary projections. Do not write mutable JavaBean POJOs or rely on external annotation processors (e.g., Lombok) for pure data containers.
- **Compact Constructors:** Perform input validation, normalization, and null checks within record compact constructors.
- **Algebraic Data Types:** Model closed domain hierarchies with `sealed interface` and `permits`.
- **Pattern Matching for `instanceof`:** Eliminate manual casting. Bind matched variables directly in the pattern expression.
- **Record Patterns:** Deconstruct nested record fields directly inside `instanceof` and `switch` expressions rather than calling accessor methods manually.
- **Switch Expressions:** Prefer expression-style `switch` (`->`) over statement-style `switch`. Use `when` clauses for guard conditions.
- **Exhaustive Checks:** When switching over `sealed` type hierarchies, omit redundant `default` branches so the compiler enforces exhaustiveness.
- **Text Blocks:** Use triple-quoted text blocks (`"""`) for multiline strings (SQL, JSON, HTML). String concatenation using `+` and manual `\n` escapes are forbidden for multiline literals.
- **Unnamed Variables & Patterns:** Use an underscore (`_`) for unreferenced pattern fields, unused lambda parameters, and ignored catch-block exception variables.
- **Flexible Constructor Bodies:** Use statements before `super(...)` to validate arguments or compute pre-constructor states, avoiding redundant private static helper methods.
- **Local Type Inference:** Use `var` only when the concrete type is obvious from the right-hand initialization. Avoid `var` when it obscures return types.
- **Sequenced Collections:** Use `getFirst()`, `getLast()`, `addFirst()`, `addLast()`, and `reversed()` instead of manual index calculations (e.g., avoid `list.get(list.size() - 1)`).
- **Immutable Collection Factories:** Prefer `List.of()`, `Set.of()`, and `Map.of()` over `Arrays.asList()` or `Collections.unmodifiableList()`.
- **Stream Gatherers:** Use `Stream.gather(...)` for custom intermediate stream transformations (such as windowing, folding, and batching).

## 4. Concurrency & Scope (Project Loom)

- **Virtual Threads:** Use virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`) for high-throughput, I/O-bound tasks.
- **No Virtual Thread Pooling:** Virtual threads are ephemeral and lightweight; do not pool them using bounded thread pools (e.g., `ThreadPoolExecutor`).
- **Context Propagation:** Use `ScopedValue` for immutable, thread-inherited contextual data (e.g., trace IDs, sampling contexts). Do not introduce new `ThreadLocal` variables in virtual-thread workflows.
- **Structured Concurrency:** Use `StructuredTaskScope` (when preview is enabled) or explicit lifecycle scopes to coordinate subtask lifecycles cleanly.
- **Synchronization Semantics:** Note that JDK 24+ eliminates carrier-thread pinning for synchronized blocks during blocking I/O (JEP 491). However, prefer `ReentrantLock` when explicit timeouts, conditions, or fair queueing policies are required.

## 5. Class-File API (Bytecode Engineering)

The standard JDK Class-File API (`java.lang.classfile`) replaces external bytecode manipulation libraries (such as ASM and Javassist). All bytecode operations must follow a symbolic-first model:

- **Native Processing:** Use `ClassFile.of()` pipelines (`ClassTransform`, `MethodTransform`, `CodeTransform`) rather than stateful visitor models.
- **Symbolic Descriptors Over Path Strings:** Always describe types and signatures using the `java.lang.constant` API (`ClassDesc`, `MethodTypeDesc`, `ConstantDescs`).
- **Forbidden Path Literals:** **Do not use ASM-style internal path strings** (e.g., `"java/lang/String"`, `"com/example/MyService"`). Always use `ClassDesc.of("com.example", "MyService")` or standard constants such as `ConstantDescs.CD_String`.
- **Forbidden Raw Signature Strings:** **Do not handwrite JVM descriptor strings** (e.g., `"(Ljava/lang/String;I)V"`). Construct method signatures via `MethodTypeDesc.of(returnDesc, paramDescs...)`.
- **Standard Method Identifiers:** Use standard constants like `ConstantDescs.INIT_NAME` and `ConstantDescs.MTD_void` for constructor declarations and invocations.
- **Immutable Transformations:** Build and transform bytecode via builder lambdas without mutating class models directly.

## 6. Disallowed & Deprecated Features

- **Manual Type Casting:** Explicit casts following `instanceof` (e.g., `if (o instanceof User) { User u = (User) o; }`) are forbidden.
- **Legacy Date and Time:** `java.util.Date`, `java.util.Calendar`, and `java.text.SimpleDateFormat` are forbidden. Use the `java.time.*` API.
- **`ThreadLocal` Leaks:** Creating new `ThreadLocal` instances for request context propagation is forbidden; use `ScopedValue`.
- **Finalizers:** Overriding `Object.finalize()` is forbidden. Use `AutoCloseable` or `java.lang.ref.Cleaner`.
- **Raw Types:** Using generic classes without type arguments is forbidden.

## 7. Naming Conventions

- **Classes, Records, Interfaces, Enums:** `UpperCamelCase`.
- **Methods & Fields:** `lowerCamelCase`.
- **Constants:** `CONSTANT_CASE` (static final immutable fields).
- **Bytecode Descriptors:** Prefix custom `ClassDesc` constants with `CD_` (e.g., `CD_TelemetryProbe`) and `MethodTypeDesc` constants with `MTD_` (e.g., `MTD_RecordFrame`), adhering to standard JDK naming conventions.
- **Ignored Identifiers:** Unused variables and ignored arguments must be named with a single underscore (`_`).

## 8. Documentation

- Use standard Javadoc on all public classes, interfaces, records, and methods.
- Include standard Javadoc tags: `@param`, `@return`, `@throws`, `@deprecated`.
- Record components must be documented using the `@param` tag on the record header.
