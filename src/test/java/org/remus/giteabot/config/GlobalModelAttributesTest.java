package org.remus.giteabot.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalModelAttributesTest {

    @Test
    void appVersion_returnsApplicationVersion() {
        ApplicationVersion applicationVersion = mock(ApplicationVersion.class);
        when(applicationVersion.get()).thenReturn("1.19.0");

        assertEquals("1.19.0", new GlobalModelAttributes(applicationVersion).appVersion());
    }

    @Test
    void buildId_combinesSourceFingerprintAndSuffix_andDetailsIncludeCommit() {
        Properties entries = new Properties();
        entries.put("version", "1.28.0-SNAPSHOT-bc3");
        entries.put("suffix", "bc3");
        entries.put("fingerprint", "3sadds987as7");
        entries.put("commit", "abc123");
        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.stream()).thenAnswer(inv -> java.util.stream.Stream.of(new BuildProperties(entries)));

        GlobalModelAttributes attributes = new GlobalModelAttributes(provider);

        assertEquals("3sadds987as7-bc3", attributes.buildId());
        assertTrue(attributes.buildDetails().contains("version 1.28.0-SNAPSHOT-bc3"));
        assertTrue(attributes.buildDetails().contains("commit abc123"));
    }

    @Test
    void buildId_withoutBuildProperties_fallsBackToDev() {
        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.stream()).thenAnswer(inv -> java.util.stream.Stream.empty());

        GlobalModelAttributes attributes = new GlobalModelAttributes(provider);

        assertEquals("dev", attributes.buildId());
        assertEquals("version dev", attributes.buildDetails());
    }
}
