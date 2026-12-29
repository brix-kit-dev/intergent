-- Point 148: the rows from before hold to V5's rules too, and this reads them without holding up those who write.
ALTER TABLE trust_audit_records VALIDATE CONSTRAINT trust_audit_records_fit_the_event;
ALTER TABLE trust_audit_records VALIDATE CONSTRAINT trust_audit_records_name_who_asked;
