package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.InstrumentMasterGateway;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

class InstrumentMappingServiceTest {

    @Test
    void resolvesTruncatedSymbolViaDhanMasterCompanyName() {
        InstrumentMasterGateway kiteGw = Mockito.mock(InstrumentMasterGateway.class);
        when(kiteGw.downloadInstrumentsCsv()).thenReturn(Optional.empty());

        DhanInstrumentService dhanInstruments = Mockito.mock(DhanInstrumentService.class);
        when(dhanInstruments.getSecurityId("MAN")).thenReturn(Optional.empty());
        when(dhanInstruments.resolveSymbolFromCompanyName("Man Industries (India) Limited")).thenReturn("MANINDS");

        InstrumentMappingService mapper = new InstrumentMappingService(kiteGw);
        mapper.setDhanInstrumentService(dhanInstruments);

        String resolved = mapper.resolveSymbol("MAN", "Man Industries (India) Limited");
        assertEquals("MANINDS", resolved);
    }
}

