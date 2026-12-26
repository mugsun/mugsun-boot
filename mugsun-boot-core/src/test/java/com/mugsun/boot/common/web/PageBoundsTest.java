package com.mugsun.boot.common.web;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PageBoundsTest {

	@Test
	void clampsPageNumAndPageSizeWithinBounds() {
		assertThat(PageBounds.num(-5)).isEqualTo(1L);
		assertThat(PageBounds.num(0)).isEqualTo(1L);
		assertThat(PageBounds.num(3)).isEqualTo(3L);

		assertThat(PageBounds.size(-10)).isEqualTo(1L);
		assertThat(PageBounds.size(0)).isEqualTo(1L);
		assertThat(PageBounds.size(20)).isEqualTo(20L);
		assertThat(PageBounds.size(500)).isEqualTo(500L);
		assertThat(PageBounds.size(5000)).isEqualTo(500L);

		assertThat(PageBounds.size(200, 100)).isEqualTo(100L);
		assertThat(PageBounds.size(0, 100)).isEqualTo(1L);
		assertThat(PageBounds.size(5, 0)).isEqualTo(1L);
	}
}
