package com.coach.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link AppConfig#noam()} binds to a non-null {@code Noam} with blank
 * fields when a deployment's {@code application.yml} omits the whole
 * {@code coach.noam} block. Without {@code @DefaultValue} on the nested record
 * and its {@code noam} component, Spring's {@code ValueObjectBinder} leaves
 * {@code noam()} {@code null} in that case, and {@code NoamController} calling
 * {@code appConfig.noam().baseUrl()} would NPE into a 500 instead of degrading
 * to blanks (the frontend treats a blank profile id as "noam unavailable").
 */
class AppConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void noamDefaultsToBlanksWhenConfigBlockAbsent() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var noam = context.getBean(AppConfig.class).noam();
            assertThat(noam).isNotNull();
            assertThat(noam.baseUrl()).isEmpty();
            assertThat(noam.profileId()).isEmpty();
            assertThat(noam.userId()).isEmpty();
            assertThat(noam.languages()).isEmpty();
        });
    }

    @Test
    void noamLanguages_flatIdsOnly_esFallsBackToFlatIdsAndOthersAreBlank() {
        runner.withPropertyValues("coach.noam.profile-id=p-es", "coach.noam.user-id=u-es").run(context -> {
            var noam = context.getBean(AppConfig.class).noam();
            assertThat(noam.profileIdFor("es")).isEqualTo("p-es");
            assertThat(noam.userIdFor("es")).isEqualTo("u-es");
            assertThat(noam.profileIdFor("en")).isEmpty();
            assertThat(noam.userIdFor("en")).isEmpty();
            assertThat(noam.languageCodes()).containsExactly("es");
        });
    }

    @Test
    void noamLanguages_perLanguageIds_boundAndPreferredOverFlatIds() {
        runner.withPropertyValues("coach.noam.profile-id=p-es", "coach.noam.user-id=u-es",
                "coach.noam.languages.en.profile-id=p-en", "coach.noam.languages.en.user-id=u-en",
                "coach.noam.languages.es.user-id=u-es-2").run(context -> {
            var noam = context.getBean(AppConfig.class).noam();
            assertThat(noam.profileIdFor("en")).isEqualTo("p-en");
            assertThat(noam.userIdFor("en")).isEqualTo("u-en");
            assertThat(noam.userIdFor("es")).isEqualTo("u-es-2");
            assertThat(noam.profileIdFor("es")).isEqualTo("p-es");
            assertThat(noam.languageCodes()).containsExactly("es", "en");
        });
    }

    @EnableConfigurationProperties(AppConfig.class)
    static class Config { }
}
