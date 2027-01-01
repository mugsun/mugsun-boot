package com.mugsun.boot.tenant;

import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantValidatorCacheTest {

	@Test
	void validateFreshBypassesWarmCacheAndInvalidatesOldSnapshot() {
		var lookup = mock(TenantLookupPort.class);
		var validator = new TenantValidator(lookup, null);
		var active = new TenantSnapshot("s1", "v1", 1, null, null, 1, 0, null);
		var disabled = new TenantSnapshot("s1", "v1", 0, null, null, 1, 0, null);
		when(lookup.findByCode("s1")).thenReturn(active, disabled);
		assertThat(validator.validate("s1")).isNull();
		assertThat(validator.validateFresh("s1")).isEqualTo("租户已停用");
		assertThat(validator.validate("s1")).isEqualTo("租户已停用");
	}

	@Test
	void missingTenantIsRetriedButMissingPackageAndEmptyGrantsAreCachedSeparately() {
		var port = mock(TenantLookupPort.class);
		var validator = new TenantValidator(port, null);
		var tenant = new TenantSnapshot("t1", "T", 1, null, null, 1, 0, null);
		when(port.findByCode("t1")).thenReturn(null).thenReturn(tenant);
		assertThat(validator.loadTenant("t1")).isNull();
		assertThat(validator.loadTenant("t1")).isSameAs(tenant);
		assertThat(validator.loadTenant("t1")).isSameAs(tenant);
		verify(port, times(2)).findByCode("t1");
		validator.evict("t1");
		assertThat(validator.loadTenant("t1")).isSameAs(tenant);
		verify(port, times(3)).findByCode("t1");

		when(port.findPackageMenuKeys(1L)).thenReturn(null).thenReturn(Set.of()).thenReturn(Set.of("User"));
		assertThat(validator.loadPackageKeys(1L)).isNull();
		assertThat(validator.loadPackageKeys(1L)).isNull();
		validator.evictPackage(1L);
		assertThat(validator.loadPackageKeys(1L)).isEmpty();
		assertThat(validator.loadPackageKeys(1L)).isEmpty();
		validator.evictPackage(1L);
		assertThat(validator.loadPackageKeys(1L)).containsExactly("User");
		verify(port, times(3)).findPackageMenuKeys(1L);
	}
}
