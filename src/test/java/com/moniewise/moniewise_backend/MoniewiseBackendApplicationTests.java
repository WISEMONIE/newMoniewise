package com.moniewise.moniewise_backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Starts the whole app. It needs the settings the server reads from the
 * environment (mail, database, keys), so it runs with the integration tests:
 * scripts/run-aml-integration-tests.sh.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class MoniewiseBackendApplicationTests {

	@Test
	void contextLoads() {
	}

}
