package com.ecommerce.seckill.controller;

import com.ecommerce.common.Result;
import com.ecommerce.seckill.entity.SeckillOrder;
import com.ecommerce.seckill.service.SeckillOrderService;
import com.ecommerce.seckill.service.SeckillService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillControllerTest {

    @Mock
    private SeckillService seckillService;

    @Mock
    private SeckillOrderService seckillOrderService;

    @InjectMocks
    private SeckillController controller;

    @Test
    void getMyOrderShouldForwardOptionalSkuId() {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo("S100");
        when(seckillOrderService.getUserOrder(9L, 1L, 1002L)).thenReturn(order);

        Result<SeckillOrder> result = controller.getMyOrder(9L, 1L, 1002L);

        assertThat(result.getData()).isSameAs(order);
        verify(seckillOrderService).getUserOrder(9L, 1L, 1002L);
    }

    @Test
    void getMyOrderWithoutSkuIdShouldPassNullForBackwardCompatibility() {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo("S101");
        when(seckillOrderService.getUserOrder(9L, 1L, null)).thenReturn(order);

        Result<SeckillOrder> result = controller.getMyOrder(9L, 1L, null);

        assertThat(result.getData()).isSameAs(order);
        verify(seckillOrderService).getUserOrder(9L, 1L, null);
    }
}
