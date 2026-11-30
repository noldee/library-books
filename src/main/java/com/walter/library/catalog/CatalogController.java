package com.walter.library.catalog;

import com.walter.library.common.Pages;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/catalog")
class CatalogController {
    private final CatalogService catalog;

    CatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/search")
    Pages<CatalogBook> search(@RequestParam String q, @RequestParam(defaultValue = "open-library") String provider,
                             @RequestParam(defaultValue = "all") String field,
                             @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return catalog.search(Provider.parse(provider), q, field, page, size);
    }

    @GetMapping("/{provider}/{id}")
    CatalogBook detail(@PathVariable String provider, @PathVariable String id) {
        return catalog.detail(Provider.parse(provider), id);
    }
}
