-- Who is paying and why: the sender's email (for the PDF receipt) and the reason for the payment.
ALTER TABLE abroad_payments ADD COLUMN sender_email varchar(120);
ALTER TABLE abroad_payments ADD COLUMN reason varchar(200);
