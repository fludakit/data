package io.github.fludakit.data.it.estore;

import io.github.fludakit.data.it.DataSourceProducer;

import jakarta.data.Limit;
import jakarta.inject.Inject;
import org.jboss.weld.junit5.auto.AddBeanClasses;
import org.jboss.weld.junit5.auto.AddPackages;
import org.jboss.weld.junit5.auto.EnableAutoWeld;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code Limit} parameter, end-to-end on H2. Jakarta Data: the method returns at most
 * {@code maxResults()} rows, skipping the first {@code startAt() - 1}, applied AFTER the sort.
 *
 * <p>The parameter used to be recognised and then dropped from the statement, so every finder below read
 * all three products whatever the limit.</p>
 */
@EnableAutoWeld
@AddPackages(Product.class)
@AddBeanClasses({DataSourceProducer.class,
                 io.github.fludakit.jdbc.cdi.JdbcClientProducer.class,
                 io.github.fludakit.jdbc.cdi.ConverterRegistryProducer.class})
class LimitParameterTest {

    @Inject ProductRepository products;

    @BeforeEach
    void seed() {
        products.save(product("Pen", "2.50"));
        products.save(product("Pencil", "1.50"));
        products.save(product("Notebook", "3.00"));
    }

    @Test
    void limitOfNKeepsTheFirstNRowsInSortOrder() {
        assertThat(products.findByPriceGreaterThanOrderByPriceAsc(BigDecimal.ZERO, Limit.of(2)))
                .extracting(Product::getName)
                .containsExactly("Pencil", "Pen");
    }

    @Test
    void aLimitRangeStartsAtItsOneBasedPositionInSortOrder() {
        // range(2, 3) is rows 2 and 3 of the sorted match: the first row is skipped, then two are kept.
        assertThat(products.findByPriceGreaterThanOrderByPriceAsc(BigDecimal.ZERO, Limit.range(2, 3)))
                .extracting(Product::getName)
                .containsExactly("Pen", "Notebook");
    }

    private static Product product(String name, String price) {
        Product product = new Product();
        product.setName(name);
        product.setPrice(new BigDecimal(price));
        return product;
    }
}