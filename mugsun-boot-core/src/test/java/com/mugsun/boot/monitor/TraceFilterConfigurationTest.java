package com.mugsun.boot.monitor;

import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.config.MugsunTraceAutoConfiguration;
import com.mugsun.core.trace.web.TraceServletFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TraceFilterConfigurationTest {

	private final WebApplicationContextRunner web = new WebApplicationContextRunner()
		.withUserConfiguration(TraceFilterConfiguration.class)
		.withConfiguration(AutoConfigurations.of(MugsunTraceAutoConfiguration.class));

	@Test
	void defaultAndCustomResolverKeepOneOrderedFilter() {
		for (var runner : new WebApplicationContextRunner[] {
			web, web.withBean(TraceResolver.class, () -> mock(TraceResolver.class)) }) {
			runner.run(context -> {
				assertThat(context).hasSingleBean(TraceServletFilter.class).hasSingleBean(TraceResolver.class);
				var registration = context.getBean(FilterRegistrationBean.class);
				assertThat(registration.getFilter()).isSameAs(context.getBean(TraceServletFilter.class));
				assertThat(registration.getOrder()).isEqualTo(-200);
			});
		}
	}

	@Test
	void orderedRegistrationUsesAnExistingFilter() {
		var filter = mock(TraceServletFilter.class);
		web.withBean(TraceServletFilter.class, () -> filter).run(context -> {
			assertThat(context).hasSingleBean(TraceServletFilter.class);
			assertThat(context.getBean(FilterRegistrationBean.class).getFilter()).isSameAs(filter);
		});
	}

	@Test
	void disabledEvenWithCustomResolver() {
		var disabled = web.withPropertyValues("mugsun.trace.enabled=false");
		disabled.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TraceResolver.class)
			.doesNotHaveBean(TraceServletFilter.class).doesNotHaveBean(FilterRegistrationBean.class));
		disabled.withBean(TraceResolver.class, () -> mock(TraceResolver.class)).run(context ->
			assertThat(context).doesNotHaveBean(TraceServletFilter.class).doesNotHaveBean(FilterRegistrationBean.class));
	}

	@Test
	void noServletRegistrationOutsideServletApplication() {
		new ApplicationContextRunner().withUserConfiguration(TraceFilterConfiguration.class).run(context ->
			assertThat(context).hasNotFailed().doesNotHaveBean(FilterRegistrationBean.class));
	}
}
