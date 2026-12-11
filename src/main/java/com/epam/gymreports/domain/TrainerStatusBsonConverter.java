package com.epam.gymreports.domain;

import org.springframework.data.convert.PropertyValueConverter;
import org.springframework.data.mongodb.core.convert.MongoConversionContext;

class TrainerStatusBsonConverter implements PropertyValueConverter<TrainerStatus, Object, MongoConversionContext> {

    @Override
    public TrainerStatus read(Object stored, MongoConversionContext context) {
        if (stored instanceof Boolean active) {
            return active ? TrainerStatus.ACTIVE : TrainerStatus.INACTIVE;
        }
        return TrainerStatus.valueOf((String) stored);
    }

    @Override
    public Boolean write(TrainerStatus status, MongoConversionContext context) {
        return status == TrainerStatus.ACTIVE;
    }
}
