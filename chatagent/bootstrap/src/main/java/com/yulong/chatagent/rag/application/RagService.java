package com.yulong.chatagent.rag.application;

import com.yulong.chatagent.agent.runtime.contract.RetrievalPlan;
import com.yulong.chatagent.agent.runtime.contract.RetrievalSource;
import com.yulong.chatagent.rag.SearchScopeResolver;
import com.yulong.chatagent.rag.embedding.OllamaEmbeddingClient;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import org.springframework.stereotype.Service;

/** RAG application boundary for embedding and contract-authorized retrieval. */
@Service
public class RagService {

    private final OllamaEmbeddingClient embeddingClient;
    private final SearchScopeResolver searchScopeResolver;

    public RagService(OllamaEmbeddingClient embeddingClient,
                      SearchScopeResolver searchScopeResolver) {
        this.embeddingClient = embeddingClient;
        this.searchScopeResolver = searchScopeResolver;
    }

    public float[] embed(String text) {
        return embeddingClient.embed(text);
    }

    public RetrievalExecutionResult similaritySearchByContract(String chatSessionId,
                                                                String query,
                                                                RetrievalPlan retrievalPlan,
                                                                RetrievalSource querySource) {
        return searchScopeResolver.searchByContract(
                chatSessionId, query, retrievalPlan, querySource);
    }
}
