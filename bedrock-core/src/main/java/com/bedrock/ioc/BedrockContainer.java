package com.bedrock.ioc;

import com.bedrock.core.BedrockLogger;
import com.bedrock.exception.BedrockException;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * The heart of the Bedrock Java Inversion of Control (IoC) Engine.
 * 
 * DESIGN PATTERN: Singleton Registry and Factory
 * Manages the lifecycle of beans as singletons.
 * Resolves dependencies recursively via Constructor Injection, ensuring immutability.
 */
public class BedrockContainer {
    
    private final ConcurrentHashMap<Class<?>, Object> beans = new ConcurrentHashMap<>();
    /** Insertion-ordered and thread-safe: lookups iterate it without ConcurrentModificationException. */
    private final Set<Class<?>> registeredClasses = new CopyOnWriteArraySet<>();
    private final ConcurrentHashMap<Class<?>, Class<?>> interfaceBindings = new ConcurrentHashMap<>();
    private final List<Object> beanLifecycleOrder = new CopyOnWriteArrayList<>();
    private final Set<Object> initializedBeans = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * 🎓 BEDROCK TUTORIAL: Dependency Inversion Principle (SOLID 'D')
     * 
     * Binds an interface abstraction to a concrete implementation.
     * When any constructor requests 'interfaceClass', the container will automatically
     * instantiate and inject 'implementationClass'.
     */
    public synchronized <T> BedrockContainer bind(Class<T> interfaceClass, Class<? extends T> implementationClass) {
        if (!interfaceClass.isInterface()) {
            throw new BedrockException(
                "Cannot bind non-interface '" + interfaceClass.getSimpleName() + "' as an abstraction.",
                "The first argument of container.bind(Interface, Implementation) must be an interface."
            );
        }
        if (implementationClass.isInterface()) {
            throw new BedrockException(
                "Cannot bind interface '" + implementationClass.getSimpleName() + "' as a concrete implementation.",
                "The second argument of container.bind(Interface, Implementation) must be a concrete class with a constructor."
            );
        }
        interfaceBindings.put(interfaceClass, implementationClass);
        registeredClasses.add(implementationClass);
        return this;
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Pre-configured Instance Registration
     * 
     * Registers an already instantiated object (such as BedrockJdbc, a DataSource, or external client)
     * as a singleton bean in the container.
     * When any component declares this type as a constructor parameter, Bedrock injects this instance.
     */
    public synchronized <T> BedrockContainer registerInstance(Class<T> type, T instance) {
        if (type == null || instance == null) {
            throw new BedrockException(
                "Cannot register null type or instance in IoC container.",
                "Provide a non-null class type and non-null instance."
            );
        }
        beans.put(type, instance);
        registeredClasses.add(type);
        beanLifecycleOrder.add(instance);
        BedrockLogger.info("BEDROCK-IOC", "Mapped instance bean: '" + type.getSimpleName() + "'");
        invokeInitMethods(instance);
        return this;
    }

    /**
     * Registers and instantiates classes, resolving their internal dependencies.
     */
    public synchronized void register(Class<?>... classes) {
        registeredClasses.addAll(Arrays.asList(classes));
        
        for (Class<?> clazz : classes) {
            resolveAndInstantiate(clazz, new HashSet<>());
        }
    }

    /**
     * Resolves a dependency recursively using Graph Traversal.
     * Uses a 'resolving' set to detect Circular Dependencies and prevent StackOverflowError.
     */
    private Object resolveAndInstantiate(Class<?> clazz, Set<Class<?>> resolving) {
        // 1. If already instantiated or pre-registered, return the singleton instance immediately
        if (beans.containsKey(clazz)) {
            return beans.get(clazz);
        }

        // If the target is an interface, resolve its bound implementation
        if (clazz.isInterface()) {
            Class<?> impl = interfaceBindings.get(clazz);
            if (impl == null) {
                impl = uniqueImplementation(clazz);
            }
            if (impl == null) {
                throw new BedrockException(
                    "Could not resolve dependency for interface '" + clazz.getSimpleName() + "'.",
                    "Ensure you bind an implementation using app.bind(" + clazz.getSimpleName() + ".class, " + clazz.getSimpleName() + "Impl.class) or register an implementation class."
                );
            }
            clazz = impl;
        }

        // If the implementation class was already instantiated, return it
        if (beans.containsKey(clazz)) {
            return beans.get(clazz);
        }

        // 2. Must be a registered class to be managed by the IoC
        if (!registeredClasses.contains(clazz)) {
            throw new BedrockException(
                "Could not resolve dependency '" + clazz.getSimpleName() + "'.",
                "Ensure that '" + clazz.getSimpleName() + "' is passed to app.register(...) in your BedrockApp startup."
            );
        }

        // 3. Circular Dependency Detection
        if (resolving.contains(clazz)) {
            throw new BedrockException(
                "Circular dependency detected! Class '" + clazz.getSimpleName() + "' is caught in an infinite resolution loop.",
                "Review the constructors of your classes. If A depends on B, and B depends on A, Bedrock cannot instantiate them. You must redesign your architecture to break the cycle."
            );
        }

        resolving.add(clazz);

        try {
            // Find the constructor. For simplicity, we use the first declared one,
            // or the one explicitly annotated with @BedrockInject.
            Constructor<?>[] constructors = clazz.getDeclaredConstructors();
            if (constructors.length == 0) {
                throw new BedrockException(
                    "No constructor found in '" + clazz.getSimpleName() + "'.",
                    "Add a public constructor to the class."
                );
            }
            
            Constructor<?> targetConstructor = constructors[0];
            for (Constructor<?> c : constructors) {
                if (c.isAnnotationPresent(BedrockInject.class)) {
                    targetConstructor = c;
                    break;
                }
            }

            targetConstructor.setAccessible(true);
            Parameter[] parameters = targetConstructor.getParameters();
            Object[] resolvedArgs = new Object[parameters.length];

            // 3. Resolve each constructor parameter recursively
            for (int i = 0; i < parameters.length; i++) {
                Class<?> paramType = parameters[i].getType();
                Class<?> actualTypeToResolve = paramType;
                
                // Polymorphism support: If param is an interface, check bindings or candidates
                if (paramType.isInterface()) {
                    Class<?> bound = interfaceBindings.get(paramType);
                    if (bound == null) {
                        bound = uniqueImplementation(paramType);
                    }
                    if (bound != null) {
                        actualTypeToResolve = bound;
                    }
                }
                
                Object dependency = resolveAndInstantiate(actualTypeToResolve, resolving);
                
                if (dependency == null) {
                    throw new BedrockException(
                        "Could not resolve dependency '" + paramType.getSimpleName() + "' required by '" + clazz.getSimpleName() + "'.",
                        "Ensure the required dependency is registered in BedrockApp. If it's an interface, ensure at least one implementation is registered or bound with app.bind()."
                    );
                }
                
                resolvedArgs[i] = dependency;
            }

            // 4. Instantiate and register the bean
            Object instance = targetConstructor.newInstance(resolvedArgs);
            beans.put(clazz, instance);
            beanLifecycleOrder.add(instance);
            
            BedrockLogger.info("BEDROCK-IOC", "Mapped bean: '" + clazz.getSimpleName() + "'");
            
            resolving.remove(clazz);

            // 5. Lifecycle hook: @BedrockInit (invoked after dependency injection)
            invokeInitMethods(instance);

            return instance;

        } catch (BedrockException e) {
            throw e; // Re-throw our custom exception
        } catch (Exception e) {
            throw new BedrockException(
                "Could not instantiate '" + clazz.getSimpleName() + "'.",
                "Ensure all its dependencies are registered correctly and constructors do not throw exceptions.",
                e
            );
        }
    }

    /**
     * Retrieves a Singleton already managed by the container.
     */
    @SuppressWarnings("unchecked")
    public <T> T getBean(Class<T> clazz) {
        if (clazz.isInterface()) {
            Class<?> impl = interfaceBindings.get(clazz);
            if (impl != null && beans.containsKey(impl)) {
                return (T) beans.get(impl);
            }
        }
        Object bean = beans.get(clazz);
        if (bean == null) {
            // Polymorphic lookup in registration order, so the answer never depends on hash order
            for (Class<?> candidate : registeredClasses) {
                if (clazz.isAssignableFrom(candidate) && beans.containsKey(candidate)) {
                    return (T) beans.get(candidate);
                }
            }
        }
        return (T) bean;
    }

    /**
     * Finds the single concrete class that implements {@code iface} among the registered classes.
     * Returns null when none does. Two or more candidates are ambiguous: Bedrock refuses to guess,
     * and asks for an explicit {@link #bind(Class, Class)}.
     */
    private Class<?> uniqueImplementation(Class<?> iface) {
        Class<?> found = null;
        for (Class<?> candidate : registeredClasses) {
            if (iface.isAssignableFrom(candidate) && !candidate.isInterface()) {
                if (found != null) {
                    throw new BedrockException(
                        "Ambiguous dependency: more than one class implements '" + iface.getSimpleName()
                            + "' ('" + found.getSimpleName() + "' and '" + candidate.getSimpleName() + "').",
                        "Choose one with app.bind(" + iface.getSimpleName() + ".class, YourImpl.class)."
                    );
                }
                found = candidate;
            }
        }
        return found;
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Concise Bean Retrieval Alias
     *
     * <p>Retrieves a Singleton already managed by the container.
     * Alias for {@link #getBean(Class)}.</p>
     *
     * @param clazz The class type to retrieve.
     * @param <T>   The bean type.
     * @return The managed singleton instance, or null if not registered.
     */
    public <T> T get(Class<T> clazz) {
        return getBean(clazz);
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Lifecycle — Post-Construction Execution
     *
     * <p>Scans the instantiated bean for methods annotated with {@link BedrockInit}.
     * Executes each init method, ensuring zero-parameter convention and proper error diagnostics.</p>
     *
     * @param instance The newly instantiated singleton bean.
     */
    private void invokeInitMethods(Object instance) {
        if (instance == null || !initializedBeans.add(instance)) {
            return;
        }

        Class<?> clazz = instance.getClass();
        for (Method method : clazz.getDeclaredMethods()) {
            if (method.isAnnotationPresent(BedrockInit.class)) {
                if (method.getParameterCount() != 0) {
                    throw new BedrockException(
                        "@BedrockInit method '" + method.getName() + "' in '" + clazz.getSimpleName() + "' must take 0 parameters.",
                        "Remove parameters from the @BedrockInit method. Dependencies should be injected via constructor instead."
                    );
                }
                try {
                    method.setAccessible(true);
                    method.invoke(instance);
                    BedrockLogger.info("BEDROCK-IOC", "Executed @BedrockInit on: " + clazz.getSimpleName() + "." + method.getName() + "()");
                } catch (Exception e) {
                    Throwable cause = (e.getCause() != null) ? e.getCause() : e;
                    throw new BedrockException(
                        "Failed to execute @BedrockInit method '" + method.getName() + "' on '" + clazz.getSimpleName() + "': " + cause.getMessage(),
                        "Review your initialization logic in " + clazz.getSimpleName() + "." + method.getName() + "().",
                        cause
                    );
                }
            }
        }
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Lifecycle — Pre-Destruction Teardown
     *
     * <p>Executes {@link BedrockDestroy} methods on all managed singleton beans in
     * <b>reverse topological order</b>: dependents are torn down before dependencies.</p>
     */
    public void destroy() {
        // Reverse iteration: tear down newer dependents before foundational dependencies
        List<Object> reversed = new java.util.ArrayList<>(beanLifecycleOrder);
        Collections.reverse(reversed);

        for (Object instance : reversed) {
            invokeDestroyMethods(instance);
        }

        beanLifecycleOrder.clear();
        initializedBeans.clear();
        beans.clear();
        registeredClasses.clear();
        interfaceBindings.clear();
    }

    private void invokeDestroyMethods(Object instance) {
        if (instance == null) {
            return;
        }

        Class<?> clazz = instance.getClass();
        for (Method method : clazz.getDeclaredMethods()) {
            if (method.isAnnotationPresent(BedrockDestroy.class)) {
                if (method.getParameterCount() != 0) {
                    BedrockLogger.warn("BEDROCK-IOC", "@BedrockDestroy method '" + method.getName() + "' in '" + clazz.getSimpleName() + "' must have 0 parameters. Skipping.");
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(instance);
                    BedrockLogger.info("BEDROCK-IOC", "Executed @BedrockDestroy on: " + clazz.getSimpleName() + "." + method.getName() + "()");
                } catch (Exception e) {
                    Throwable cause = (e.getCause() != null) ? e.getCause() : e;
                    BedrockLogger.error("BEDROCK-IOC", "Error executing @BedrockDestroy on " + clazz.getSimpleName() + "." + method.getName() + "(): " + cause.getMessage());
                }
            }
        }
    }
}

