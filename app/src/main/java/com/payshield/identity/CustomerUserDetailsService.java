package com.payshield.identity;

import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

@Service
class CustomerUserDetailsService implements UserDetailsService {
    private final CustomerRepository customers;
    CustomerUserDetailsService(CustomerRepository customers) { this.customers = customers; }

    @Override
    public UserDetails loadUserByUsername(String email) {
        return customers.findByEmailIgnoreCase(Emails.normalise(email))
            .map(c -> new CustomerPrincipal(c.getId(), c.getPasswordHash(), c.getRole()))
            .orElseThrow(() -> new UsernameNotFoundException("bad credentials"));   // never echo the email
    }
}
