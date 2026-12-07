package com.shwetraj.billing.repository;

import com.shwetraj.billing.entity.InvoiceLine;
import com.shwetraj.billing.entity.InvoiceLineType;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface InvoiceLineRepository extends JpaRepository<InvoiceLine, Long> {

    List<InvoiceLine> findByInvoiceId(Long invoiceId);

    void deleteByInvoiceId(Long invoiceId);

    void deleteByInvoiceIdAndLineTypeIn(Long invoiceId, Collection<InvoiceLineType> lineTypes);
}
