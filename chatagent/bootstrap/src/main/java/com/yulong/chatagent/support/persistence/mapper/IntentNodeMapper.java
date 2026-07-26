package com.yulong.chatagent.support.persistence.mapper;

import com.yulong.chatagent.support.dto.IntentNodeDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * MyBatis mapper for current intent tree nodes.
 */
@Mapper
public interface IntentNodeMapper {

    List<IntentNodeDTO> selectByAgentId(String agentId);

    IntentNodeDTO selectById(String id);

    int insert(IntentNodeDTO intentNode);

    int updateById(IntentNodeDTO intentNode);

    int deleteByIds(@Param("ids") List<String> ids);
}
