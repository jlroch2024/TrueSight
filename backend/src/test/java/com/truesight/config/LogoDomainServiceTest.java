package com.truesight.config;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What is remembered about each company's logo, and how long one request may spend asking. */
class LogoDomainServiceTest {

    private final LogoDomainClient client = mock(LogoDomainClient.class);
    private final AtomicLong now = new AtomicLong();
    private final LogoDomainService service = new LogoDomainService(client, now::get);

    @Test
    void aLookupThatFailsIsNotRememberedAndTheRestOfThatRequestWaitsForTheNext() {
        when(client.domainOf("Amkor Technology"))
                .thenThrow(new LogoDomainClient.Unreachable())
                .thenReturn(Optional.of("amkor.com"));
        when(client.domainOf("Fabrinet")).thenReturn(Optional.empty());

        assertThat(service.domainsOf(List.of("Amkor Technology", "Fabrinet"))).isEmpty();
        verify(client, never()).domainOf("Fabrinet");

        assertThat(service.domainsOf(List.of("Amkor Technology", "Fabrinet")))
                .containsExactlyEntriesOf(java.util.Map.of("Amkor Technology", "amkor.com"));
        verify(client, times(2)).domainOf("Amkor Technology");
        verify(client, times(1)).domainOf("Fabrinet");
    }

    @Test
    void oneRequestStopsAskingOnceItsTimeIsSpentAndTheNextCarriesOn() {
        when(client.domainOf(anyString())).thenAnswer(call -> {
            now.addAndGet(LogoDomainService.BUDGET.toNanos() / 2 + 1);
            return Optional.empty();
        });

        service.domainsOf(List.of("First", "Second", "Third"));
        verify(client).domainOf("First");
        verify(client).domainOf("Second");
        verify(client, never()).domainOf("Third");

        service.domainsOf(List.of("First", "Second", "Third"));
        verify(client).domainOf("Third");
    }

    @Test
    void namesAreForgottenAllAtOnceBeforeTheyFillTheMemory() {
        when(client.domainOf(anyString())).thenReturn(Optional.empty());
        for (int i = 0; i < LogoDomainService.MOST_REMEMBERED; i++) {
            service.domainsOf(List.of("Company " + i));
        }

        service.domainsOf(List.of("One More"));
        service.domainsOf(List.of("Company 0"));

        verify(client, times(2)).domainOf("Company 0");
    }
}
