package com.ecommerce.product.controller;

import com.ecommerce.common.Result;
import com.ecommerce.product.dto.ProductSearchRequest;
import com.ecommerce.product.entity.Sku;
import com.ecommerce.product.service.ProductService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 搜索参数校验与商品内部控制器路由迁至 {@code /internal/product} 的回归测试。
 */
class SearchAndInternalProductControllerTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void searchRequestShouldRejectOutOfBoundsPageAndSize() {
        ProductSearchRequest req = new ProductSearchRequest();
        req.setPage(0);
        req.setSize(1000);
        req.setMinPrice(-1.0);

        Set<ConstraintViolation<ProductSearchRequest>> violations = validator.validate(req);

        assertThat(violations).hasSize(3);
    }

    @Test
    void searchRequestShouldAcceptValidPaginationBounds() {
        ProductSearchRequest req = new ProductSearchRequest();
        req.setKeyword("iPhone");
        req.setPage(1);
        req.setSize(100);
        req.setMinPrice(0.0);
        req.setMaxPrice(9999.0);

        assertThat(validator.validate(req)).isEmpty();
    }

    @Test
    void searchControllerShouldDeclareValidAnnotationOnRequestBody() throws NoSuchMethodException {
        Method method = SearchController.class.getMethod("search", ProductSearchRequest.class);
        assertThat(method.getParameters()[0].isAnnotationPresent(Valid.class)).isTrue();
    }

    @Test
    void internalProductControllerShouldBeMappedUnderInternalProductAndForwardOrderNo() {
        RequestMapping mapping = InternalProductController.class.getAnnotation(RequestMapping.class);
        assertThat(mapping).isNotNull();
        assertThat(mapping.value()).containsExactly("/internal/product");

        ProductService productService = mock(ProductService.class);
        InternalProductController controller = new InternalProductController(productService);
        when(productService.deductStock(1L, 2, "S100")).thenReturn(true);
        when(productService.restoreStock(1L, 2, "S100")).thenReturn(true);
        Sku sku = new Sku();
        sku.setId(1L);
        when(productService.getSkuById(1L)).thenReturn(sku);

        assertThat(controller.deductStock(1L, 2, "S100")).extracting(Result::getData).isEqualTo(true);
        assertThat(controller.restoreStock(1L, 2, "S100")).extracting(Result::getData).isEqualTo(true);
        assertThat(controller.getSkuInternal(1L)).extracting(Result::getData).isSameAs(sku);

        verify(productService).deductStock(1L, 2, "S100");
        verify(productService).restoreStock(1L, 2, "S100");
        verify(productService).getSkuById(1L);
    }
}
