package com.yulong.chatagent.intent.model.response;

import com.yulong.chatagent.intent.model.vo.IntentNodeVO;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * The single current intent tree for the internal assistant.
 */
@Data
@AllArgsConstructor
public class GetIntentTreeResponse {
    private List<IntentNodeVO> nodes;
}
