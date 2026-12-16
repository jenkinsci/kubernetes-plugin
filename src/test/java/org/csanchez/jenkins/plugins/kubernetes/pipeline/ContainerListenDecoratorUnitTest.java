/*
 * Copyright 2026 CloudBees, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ContainerListenDecoratorUnitTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final PrintStream logger = new PrintStream(out, true, StandardCharsets.UTF_8);

    private String log() {
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void validNamesAreExported() {
        assertTrue(ContainerListenDecorator.isExportable("FOO_BAR", logger));
        assertTrue(ContainerListenDecorator.isExportable("_x1", logger));
        assertEquals("", log());
    }

    @Test
    void globalLibraryVersionIsSkippedQuietly() {
        assertFalse(ContainerListenDecorator.isExportable("library.FANCYDAN.version", logger));
        assertFalse(ContainerListenDecorator.isExportable("library.my-lib.version", logger));
        assertEquals("", log());
    }

    @Test
    void otherInvalidNamesAreSkippedWithWarning() {
        assertFalse(ContainerListenDecorator.isExportable("foo-bar", logger));
        assertFalse(ContainerListenDecorator.isExportable("library.FANCYDAN.other", logger));
        assertEquals(
                "Ignoring unsupported env var foo-bar" + System.lineSeparator()
                        + "Ignoring unsupported env var library.FANCYDAN.other" + System.lineSeparator(),
                log());
    }
}
