package com.m3u.data.parser.xtream

import com.m3u.data.api.OkhttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import javax.inject.Inject

internal class XtreamParserImpl @Inject constructor(
	@OkhttpClient(true) private val okHttpClient: OkHttpClient,
) : XtreamParser {
	private val delegate = dev.oxyroid.parser.xtream.XtreamParserImpl(okHttpClient)

	private fun delegate(userAgent: String?) = if (userAgent.isNullOrBlank()) delegate else {
		dev.oxyroid.parser.xtream.XtreamParserImpl(
			okHttpClient.newBuilder()
				.addInterceptor { chain ->
					chain.proceed(chain.request().newBuilder().header("User-Agent", userAgent).build())
				}
				.build()
		)
	}

	override suspend fun getSeriesInfoOrThrow(
		input: XtreamInput,
		seriesId: Int,
		userAgent: String?,
	): XtreamChannelInfo = delegate(userAgent).getSeriesInfoOrThrow(input, seriesId)

	override fun parse(input: XtreamInput, userAgent: String?): Flow<XtreamData> =
		delegate(userAgent).parse(input)
			.asFlow()
			.flowOn(Dispatchers.Default)

	override suspend fun getInfo(input: XtreamInput): XtreamInfo = delegate.getInfo(input)

	override suspend fun getXtreamOutput(input: XtreamInput, userAgent: String?): XtreamOutput =
		delegate(userAgent).getXtreamOutput(input)
}