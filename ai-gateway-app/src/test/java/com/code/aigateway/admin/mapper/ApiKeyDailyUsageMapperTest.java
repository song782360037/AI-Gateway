package com.code.aigateway.admin.mapper;

import com.code.aigateway.admin.model.dataobject.ApiKeyDailyUsageDO;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyDailyUsageMapperTest {

    /** Resolve pending mapper statements the same way the first admin status request does. */
    @Test
    void resolvesSessionCleanupAndDailyUsageMappings() {
        Configuration configuration = new Configuration();
        configuration.addMapper(ApiKeyDailyUsageMapper.class);
        configuration.addMapper(AdminSessionMapper.class);

        assertThat(configuration.hasStatement(AdminSessionMapper.class.getName() + ".revokeExpiredSessions")).isTrue();
        var query = configuration.getMappedStatement(ApiKeyDailyUsageMapper.class.getName() + ".selectByConfigIdAndDate");
        assertThat(query.getResultMaps()).singleElement().satisfies(map -> {
            assertThat(map.getType()).isEqualTo(ApiKeyDailyUsageDO.class);
            assertThat(map.getMappedProperties()).containsExactlyInAnyOrder(
                    "id", "apiKeyConfigId", "statDate", "usedTokenCount", "usedCost", "updateTime");
        });
    }
}
