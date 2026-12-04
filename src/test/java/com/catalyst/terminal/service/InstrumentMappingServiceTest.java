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

    @Test
    void rejectsComplianceStoplistSymbolRegAndResolvesViaCompanyName() {
        InstrumentMasterGateway kiteGw = Mockito.mock(InstrumentMasterGateway.class);
        when(kiteGw.downloadInstrumentsCsv()).thenReturn(Optional.empty());

        DhanInstrumentService dhanInstruments = Mockito.mock(DhanInstrumentService.class);
        when(dhanInstruments.getSecurityId("REG")).thenReturn(Optional.empty());
        when(dhanInstruments.resolveSymbolFromCompanyName("Alpex Solar Limited")).thenReturn("ALPEXSOLAR");

        InstrumentMappingService mapper = new InstrumentMappingService(kiteGw);
        mapper.setDhanInstrumentService(dhanInstruments);

        String resolved = mapper.resolveSymbol("REG", "Alpex Solar Limited");
        assertEquals("ALPEXSOLAR", resolved);
    }

    @Test
    void resolvesTruncatedSymbolSukhjitToSukhjitsViaCompanyName() {
        InstrumentMasterGateway kiteGw = Mockito.mock(InstrumentMasterGateway.class);
        when(kiteGw.downloadInstrumentsCsv()).thenReturn(Optional.empty());

        DhanInstrumentService dhanInstruments = Mockito.mock(DhanInstrumentService.class);
        when(dhanInstruments.getSecurityId("SUKHJIT")).thenReturn(Optional.empty());
        when(dhanInstruments.resolveSymbolFromCompanyName("Sukhjit Starch & Chemicals Limited")).thenReturn("SUKHJITS");

        InstrumentMappingService mapper = new InstrumentMappingService(kiteGw);
        mapper.setDhanInstrumentService(dhanInstruments);

        String resolved = mapper.resolveSymbol("SUKHJIT", "Sukhjit Starch & Chemicals Limited");
        assertEquals("SUKHJITS", resolved);
    }
}

