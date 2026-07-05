package org.setu.core.domain;

import java.util.Optional;

/**
 * A single, discoverable unit of test work: either an entire test class or
 * one specific test method within a class.
 *
 * <p>Instances are produced by a test-discovery adapter (initially targeting
 * Maven + JUnit) and consumed by the scheduling engine, which groups them
 * into {@link ExecutionBatch}es, and ultimately by a worker, which executes
 * them and reports outcomes via {@link TestResult}.
 *
 * @param id             the unique identifier correlating this unit across
 *                       scheduling, execution, and result aggregation
 * @param testClassName  the fully-qualified name of the test class (e.g.
 *                       {@code "org.example.UserServiceTest"})
 * @param testMethodName the specific test method name, or {@code null} if
 *                       this unit represents the whole test class
 */
public record TestUnit(TestUnitId id, String testClassName, String testMethodName) {

    public TestUnit {
        if (id == null) {
            throw new IllegalArgumentException("id must not be null");
        }
        if (testClassName == null || testClassName.isBlank()) {
            throw new IllegalArgumentException("testClassName must not be null or blank");
        }
        if (testMethodName != null && testMethodName.isBlank()) {
            throw new IllegalArgumentException("testMethodName must not be blank when provided");
        }
    }

    /**
     * Creates a class-level test unit, representing every test method within
     * {@code testClassName}.
     */
    public static TestUnit ofClass(TestUnitId id, String testClassName) {
        return new TestUnit(id, testClassName, null);
    }

    /**
     * Creates a method-level test unit, representing a single test method.
     */
    public static TestUnit ofMethod(TestUnitId id, String testClassName, String testMethodName) {
        return new TestUnit(id, testClassName, testMethodName);
    }

    /**
     * @return {@code true} if this unit targets a single test method rather
     * than an entire test class
     */
    public boolean isMethodLevel() {
        return testMethodName != null;
    }

    /**
     * @return the test method name, if this is a method-level unit
     */
    public Optional<String> methodName() {
        return Optional.ofNullable(testMethodName);
    }

    /**
     * @return the conventional {@code ClassName#methodName} form for
     * method-level units, or just the class name otherwise
     */
    public String qualifiedName() {
        return isMethodLevel() ? testClassName + "#" + testMethodName : testClassName;
    }
}
