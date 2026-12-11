package org.jqassistant.plugin.docker.impl.scanner.registry.client.model;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * A manifest index (OCI) or manifest list (Docker), i.e. a list of platform specific manifests.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Getter
@Setter
@ToString
public class ManifestIndex {

    public static final String MEDIA_TYPE = "application/vnd.docker.distribution.manifest.list.v2+json";

    public static final String OCI_MEDIA_TYPE = "application/vnd.oci.image.index.v1+json";

    public static final List<String> MEDIA_TYPES = List.of(MEDIA_TYPE, OCI_MEDIA_TYPE);

    private List<Entry> manifests;

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    @Setter
    @ToString(callSuper = true)
    public static class Entry extends BlobReference {

        private Platform platform;

        private Map<String, String> annotations;

    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @Getter
    @Setter
    @ToString
    public static class Platform {

        private String architecture;

        private String os;

        private String variant;

    }
}
