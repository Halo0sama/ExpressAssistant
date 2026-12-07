package com.halo.expressassistant.ui

import com.halo.expressassistant.data.ExpressItem
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrderGoodsLookupTest {
    @Test fun marketplaceTakesPriorityOverCarrier() {
        val item = ExpressItem("test", "JDKD", "京东物流", "ABC12345678", provider = "CaiNiao")
        assertEquals("taobao", OrderGoodsLookup.channelOf(item))
        assertEquals("pdd", OrderGoodsLookup.channelOf(item.copy(source = "pdd")))
        assertNull(OrderGoodsLookup.channelOf(item.copy(provider = "ShunFeng")))
    }

    @Test fun cainiaoUsesTheMatchingBuyerParcelAndSkipsImageryWithoutATitle() {
        val response = JSONObject("""
            {"ret":["SUCCESS::调用成功"],"data":{"result":[
              {"mailNo":"OTHER", "packageItems":[{"goodsName":"其他运单商品"}]},
              {"mailNo":"ABC12345678", "extPackageAttr":{"isBuyer":"false"}},
              {"mailNo":"abc12345678", "extPackageAttr":{"isBuyer":true},"packageItems":[
                {"goodsName":null,"itemPic":"//wrong.png"},
                {"goodsName":"测试商品","itemPic":"//right.png","goodsQuantity":2}
              ]}
            ]}}
        """.trimIndent())

        val result = CaiNiaoGoodsResolver.parseGoodsFromResult(
            requireNotNull(CaiNiaoGoodsResolver.selectParcel(response, "ABC12345678"))
        )
        assertEquals(true, result.buyerAccess)
        assertEquals("测试商品", result.goods?.name)
        assertEquals("https://right.png", result.goods?.imageUrl)
        assertNull(CaiNiaoGoodsResolver.selectParcel(response, "UNRELATED"))
    }

    @Test fun cainiaoGuestAccessDoesNotReturnAProduct() {
        val parcel = JSONObject("""{"extPackageAttr":{"isBuyer":false},"fullTraceDetail":[{"desc":"已发货"}]}""")
        val result = CaiNiaoGoodsResolver.parseGoodsFromResult(parcel)
        assertEquals(false, result.buyerAccess)
        assertNull(result.goods)
    }

    @Test fun pddMatchesTheRequestedOrderAndWaybill() {
        val list = JSONObject("""
            {"orders":[
              {"order_sn":"first","tracking_number":"TRACK12345","order_goods":[{"goods_name":"其他订单"}]},
              {"order_sn":"target","tracking_number":"TRACK67890","order_goods":[
                {"goods_image_url":"//placeholder.png"},
                {"goods_name":"订单商品","goods_image_url":"//correct.png"}
              ]}
            ]}
        """.trimIndent())
        assertEquals("订单商品", PddListFetcher.goodsForOrder(list, "target", "TRACK67890")?.name)
        assertNull(PddListFetcher.goodsForOrder(list, "target", "TRACK12345"))
        assertNull(PddListFetcher.goodsForOrder(list, "missing", "TRACK67890"))
    }
}
