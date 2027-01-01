/**
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nebula.plugin.release.git.opinion

import spock.lang.Specification

import java.time.LocalDateTime

class TimestampPrecisionSpec extends Specification {

    def 'uses the calendar year for #precision at the end of December'() {
        given:
        // the week of this day belongs to 2025
        def date = LocalDateTime.of(2024, 12, 31, 10, 20, 30, 456_000_000)

        expect:
        date.format(precision.dateTimeFormatter) == expected

        where:
        precision                       | expected
        TimestampPrecision.DAYS         | '20241231'
        TimestampPrecision.HOURS        | '2024123110'
        TimestampPrecision.MINUTES      | '202412311020'
        TimestampPrecision.SECONDS      | '20241231102030'
        TimestampPrecision.MILLISECONDS | '20241231102030456'
    }
}
