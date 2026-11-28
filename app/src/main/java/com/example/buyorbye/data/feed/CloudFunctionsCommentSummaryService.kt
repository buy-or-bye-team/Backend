package com.example.buyorbye.data.feed

import com.google.firebase.functions.FirebaseFunctions
import kotlinx.coroutines.tasks.await

/** Calls the summarizeWishComments Cloud Function (functions/index.js), which uses OpenAI. */
class CloudFunctionsCommentSummaryService(
    private val functions: FirebaseFunctions = FirebaseFunctions.getInstance()
) : CommentSummaryService {

    override suspend fun summarize(wishId: String, forceRefresh: Boolean): String {
        val result = functions
            .getHttpsCallable(FUNCTION_NAME)
            .call(mapOf("wishId" to wishId, "forceRefresh" to forceRefresh))
            .await()
        return (result.getData() as? Map<*, *>)?.get("summary") as? String
            ?: throw IllegalStateException("Could not summarize the comments. Please try again.")
    }

    private companion object {
        const val FUNCTION_NAME = "summarizeWishComments"
    }
}
