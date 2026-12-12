/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.service.extrepo.ctx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.model.extrepo.DeploySrvModel;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProductDeployDAGBuildContextTest {

    @ParameterizedTest
    @CsvSource({"0,1,2", "0,2,1", "1,0,2", "1,2,0", "2,0,1", "2,1,0"})
    void retainsEveryVersionAndSelectsHighestRegardlessOfInputOrder(int first, int second, int third) {
        FrameServiceEntity source = service("DS", "3.4.1");
        FrameServiceEntity intermediate = service("DS", "3.4.2");
        FrameServiceEntity target = service("DS", "3.4.3");
        List<FrameServiceEntity> versions = List.of(source, intermediate, target);

        ProductDeployDAGBuildContext context = new ProductDeployDAGBuildContext(
                List.of(versions.get(first), versions.get(second), versions.get(third)));

        assertAll(
                () -> assertThat(context.getHighestVersionSrv("DS")).isSameAs(target),
                () -> assertThat(context.getSrvEntity(request("DS", "3.4.1"))).isSameAs(source),
                () -> assertThat(context.getSrvEntity(request("DS", "3.4.2"))).isSameAs(intermediate),
                () -> assertThat(context.getSrvEntity(request("DS", "3.4.3"))).isSameAs(target));
    }

    @Test
    void keepsInterleavedServicesAndTheirVersionsIsolated() {
        FrameServiceEntity dsSource = service("DS", "3.4.1");
        FrameServiceEntity dsTarget = service("DS", "3.4.3");
        FrameServiceEntity kafkaSource = service("KAFKA", "3.4.1");
        FrameServiceEntity kafkaTarget = service("KAFKA", "3.4.3");
        ProductDeployDAGBuildContext context = new ProductDeployDAGBuildContext(
                List.of(dsTarget, kafkaSource, dsSource, kafkaTarget));

        assertAll(
                () -> assertThat(context.getHighestVersionSrv("DS")).isSameAs(dsTarget),
                () -> assertThat(context.getHighestVersionSrv("KAFKA")).isSameAs(kafkaTarget),
                () -> assertThat(context.getSrvEntity(request("DS", "3.4.1"))).isSameAs(dsSource),
                () -> assertThat(context.getSrvEntity(request("DS", "3.4.3"))).isSameAs(dsTarget),
                () -> assertThat(context.getSrvEntity(request("KAFKA", "3.4.1"))).isSameAs(kafkaSource),
                () -> assertThat(context.getSrvEntity(request("KAFKA", "3.4.3"))).isSameAs(kafkaTarget));
    }

    private static FrameServiceEntity service(String name, String version) {
        return new FrameServiceEntity().setServiceName(name).setServiceVersion(version);
    }

    private static DeploySrvModel request(String name, String version) {
        DeploySrvModel request = new DeploySrvModel();
        request.setName(name);
        request.setVersion(version);
        return request;
    }
}
