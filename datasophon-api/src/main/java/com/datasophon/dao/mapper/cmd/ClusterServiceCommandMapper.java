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

package com.datasophon.dao.mapper.cmd;

import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * 集群服务操作指令表
 *
 * @author gaodayu
 */
@Mapper
public interface ClusterServiceCommandMapper extends BaseMapper<ClusterServiceCommandEntity> {

    /** Completed version-changing commands only; instance ids must be non-empty. */
    @Select("""
            <script>
            SELECT service_instance_id, command_type, MAX(end_time) AS end_time
            FROM t_ddh_cluster_service_command
            WHERE cluster_id = #{clusterId} AND command_state = #{successState}
              AND command_type IN (#{installType}, #{upgradeType}) AND end_time IS NOT NULL
              AND service_instance_id IN
              <foreach collection="instanceIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY service_instance_id, command_type
            </script>
            """)
    List<ClusterServiceCommandEntity> selectVersionCompletions(@Param("clusterId") Integer clusterId,
                                                               @Param("instanceIds") List<Integer> instanceIds, @Param("installType") int installType,
                                                               @Param("upgradeType") int upgradeType, @Param("successState") int successState);

    default ClusterServiceCommandEntity getCommandById(String commandId) {
        return selectOne(
                new QueryWrapper<ClusterServiceCommandEntity>().eq("command_id", commandId));
    }
}
